package com.mineledger.backend.online;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.auth.AuthException;

/**
 * The signed-in person's profile and first-login setup (onboarding), as the MineLedger server holds it.
 *
 * <p>The server decides everything: whether setup is complete, what the saved name is, and whether an email
 * address is verified. This class only asks, and sends a display name. It never sends a role, a user ID or
 * an email address, and it never touches local practice, progress or XP. Nothing is written to disk: the
 * profile is fetched again after each sign-in.
 *
 * <p>Setup is never forced without the server. A profile that cannot be loaded is {@link State#UNAVAILABLE},
 * which prompts nobody; offline practice does not involve this class at all.
 *
 * <p>Threading: owner thread only; results are applied on {@code ownerThread} and stale ones dropped.
 */
public final class ProfileSetup {
    public enum State {
        /** Nobody is signed in, or nothing has been asked yet. */
        EMPTY,
        LOADING,
        /** The server says this person has not completed profile setup. */
        NEEDS_SETUP,
        /** Setup is complete and the saved profile is known. */
        READY,
        /** The profile could not be loaded. Nothing is assumed about it and nobody is prompted. */
        UNAVAILABLE
    }

    /** The server's limit, counted in characters (code points). */
    public static final int MAX_NAME_LENGTH = 40;

    private final Supplier<? extends ProfileApi> api;
    private final TokenSource tokens;
    private final Executor ownerThread;
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private State state = State.EMPTY;
    private long ticket;
    private String loadedFor;
    private String promptedFor;
    private RemoteProfile profile;
    private String problem;
    private boolean saving;
    private String saveProblem;

    public ProfileSetup(Supplier<? extends ProfileApi> api, TokenSource tokens, Executor ownerThread) {
        this.api = api;
        this.tokens = tokens;
        this.ownerThread = ownerThread;
    }

    public State state() { return state; }
    /** Present in {@link State#NEEDS_SETUP} and {@link State#READY}. */
    public Optional<RemoteProfile> profile() { return Optional.ofNullable(profile); }
    /** Why the profile could not be loaded. */
    public Optional<String> problem() { return Optional.ofNullable(problem); }
    public boolean saving() { return saving; }
    /** Why the last save did not happen, for the person typing. The saved profile is unchanged. */
    public Optional<String> saveProblem() { return Optional.ofNullable(saveProblem); }
    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }

    /** Forgets everything, for example when the person signs out. One person's profile is never shown for another. */
    public void clear() {
        ticket++;
        state = State.EMPTY;
        loadedFor = null;
        promptedFor = null;
        profile = null;
        problem = null;
        saving = false;
        saveProblem = null;
    }

    /**
     * Makes sure the signed-in person's profile has been asked for. Does nothing if it is already known or
     * on its way, and nothing after a failure: {@link #retry()} is the deliberate second attempt. Safe to
     * call whenever the account or connection changes.
     */
    public void open() {
        Optional<String> user = tokens.userId();
        if (user.isEmpty()) {
            clear();
            return;
        }
        if (loadedFor != null && !user.get().equals(loadedFor)) clear();
        if (state == State.EMPTY) load(user.get());
    }

    /**
     * Lets the next {@link #open()} ask again after a failed load. Sends nothing by itself, so it is safe to
     * call when the app is opened whether or not the server can be reached.
     */
    public void forgetFailure() {
        if (state == State.UNAVAILABLE) {
            state = State.EMPTY;
            problem = null;
        }
    }

    /** Asks again now after a failed load, because the person pressed Retry. */
    public void retry() {
        forgetFailure();
        open();
    }

    private void load(String user) {
        long mine = ++ticket;
        loadedFor = user;
        state = State.LOADING;
        problem = null;
        Authorized.call(tokens, ownerThread, token -> api.get().profile(token)).whenCompleteAsync((loaded, failure) -> {
            if (mine != ticket) return;
            if (failure != null) {
                state = State.UNAVAILABLE;
                profile = null;
                problem = describe(failure, "Your profile could not be loaded");
            } else {
                accept(loaded);
            }
            changed();
        }, ownerThread);
    }

    private void accept(RemoteProfile loaded) {
        profile = loaded;
        state = loaded.onboardingCompleted() ? State.READY : State.NEEDS_SETUP;
    }

    /**
     * True once per sign-in while the server says setup is incomplete: the moment to show the setup screen.
     * Call {@link #prompted()} when it is shown, so a person who chooses "Later" is not asked again until
     * they next sign in or restart the game.
     */
    public boolean shouldPrompt() {
        return state == State.NEEDS_SETUP && loadedFor != null && !loadedFor.equals(promptedFor) && tokens.userId().equals(Optional.of(loadedFor));
    }

    public void prompted() { promptedFor = loadedFor; }

    /** A problem that can be seen without asking the server, or empty. The server still has the final say. */
    public static Optional<String> nameProblem(String name) {
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty()) return Optional.of("Enter a display name.");
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_NAME_LENGTH) {
            return Optional.of("A display name can be at most " + MAX_NAME_LENGTH + " characters long.");
        }
        if (trimmed.codePoints().anyMatch(Character::isISOControl)) {
            return Optional.of("A display name cannot contain line breaks or control characters.");
        }
        return Optional.empty();
    }

    /**
     * Sends the display name to the server, which validates it, stores it and completes setup. Ignored while
     * a save is in flight or when no profile is loaded for the signed-in person. On failure the profile is
     * unchanged and {@link #saveProblem()} says why; trying again is always safe.
     */
    public void save(String displayName) {
        if (saving || profile == null || !tokens.userId().equals(Optional.ofNullable(loadedFor))) return;
        Optional<String> invalid = nameProblem(displayName);
        if (invalid.isPresent()) {
            saveProblem = invalid.get();
            changed();
            return;
        }
        String name = displayName.strip();
        long mine = ++ticket;
        saving = true;
        saveProblem = null;
        Authorized.call(tokens, ownerThread, token -> api.get().saveProfile(token, name)).whenCompleteAsync((saved, failure) -> {
            if (mine != ticket) return;
            saving = false;
            if (failure != null) saveProblem = describeSave(failure);
            else accept(saved);
            changed();
        }, ownerThread);
        changed();
    }

    /** Dismisses the last save's explanation, for example when the setup screen is closed. */
    public void dismissSaveProblem() { saveProblem = null; }

    private static String describeSave(Throwable failure) {
        Throwable cause = AuthException.unwrap(failure);
        if (Authorized.status(cause) == 422) {
            // The server's own sentence about the name, when it gave one.
            return cause instanceof BackendException known && known.detail().isPresent() ? RemoteProfile.plain(known.detail().get())
                    : "The MineLedger server did not accept this name.";
        }
        return describe(failure, "Your profile was not saved") + " You can try again.";
    }

    private static String describe(Throwable failure, String what) {
        Throwable cause = AuthException.unwrap(failure);
        return switch (Authorized.status(cause)) {
            case 401 -> what + ": your sign-in has expired. Sign in again from Settings.";
            case 403 -> what + ": the MineLedger server refused this account. Ask your teacher or administrator.";
            case 404 -> what + ": this MineLedger server does not support profiles yet.";
            default -> what + ": " + (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
        };
    }

    private void changed() {
        for (Runnable listener : List.copyOf(listeners)) listener.run();
    }
}
