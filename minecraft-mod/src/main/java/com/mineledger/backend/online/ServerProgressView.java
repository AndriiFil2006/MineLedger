package com.mineledger.backend.online;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.CurriculumApi;
import com.mineledger.backend.RemoteCurriculum.AssignmentDetail;
import com.mineledger.backend.auth.AuthException;

/**
 * The signed-in student's official progress for the Progress tab: total XP and each available
 * assignment's mastery, exactly as the server reports them, with the server's own titles.
 *
 * <p>Read-only. It is never mixed with local practice progress; the two are shown under separate labels.
 *
 * <p>Threading: owner thread only; results are applied on {@code ownerThread} and stale ones dropped.
 */
public final class ServerProgressView {
    public enum State { EMPTY, LOADING, LOADED, FAILED }

    /** One assignment's server progress with the titles needed to show it. */
    public record Entry(AssignmentDetail assignment, RemoteProgress.Assignment progress) { }

    private record Loaded(int totalXp, List<Entry> entries) { }

    private final Supplier<? extends ProgressApi> progressApi;
    private final Supplier<? extends CurriculumApi> curriculumApi;
    private final TokenSource tokens;
    private final Executor ownerThread;
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private State state = State.EMPTY;
    private long ticket;
    private String loadedFor;
    private int totalXp;
    private List<Entry> entries = List.of();
    private String problem;

    public ServerProgressView(Supplier<? extends ProgressApi> progressApi, Supplier<? extends CurriculumApi> curriculumApi,
            TokenSource tokens, Executor ownerThread) {
        this.progressApi = progressApi;
        this.curriculumApi = curriculumApi;
        this.tokens = tokens;
        this.ownerThread = ownerThread;
    }

    public State state() { return state; }
    public int totalXp() { return totalXp; }
    public List<Entry> entries() { return entries; }
    public Optional<String> problem() { return Optional.ofNullable(problem); }
    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }

    /** Forgets what was loaded, for example when the student signs out or the connection is gone. */
    public void clear() {
        ticket++;
        state = State.EMPTY;
        loadedFor = null;
        totalXp = 0;
        entries = List.of();
        problem = null;
    }

    /** Fetches the current progress of whoever is signed in. One student's progress is never shown for another. */
    public void refresh() {
        Optional<String> user = tokens.userId();
        if (user.isEmpty()) {
            clear();
            return;
        }
        if (!user.get().equals(loadedFor)) clear();
        long mine = ++ticket;
        if (state != State.LOADED) state = State.LOADING;
        problem = null;
        Authorized.call(tokens, ownerThread, token -> progressApi.get().progress(token)).thenCompose(summary -> {
            List<CompletableFuture<AssignmentDetail>> details = summary.assignments().stream()
                    .map(assignment -> curriculumApi.get().assignment(assignment.assignmentId())).toList();
            return CompletableFuture.allOf(details.toArray(CompletableFuture[]::new)).thenApply(done -> {
                List<Entry> loaded = new ArrayList<>();
                for (int i = 0; i < details.size(); i++) {
                    AssignmentDetail detail = details.get(i).join();
                    RemoteProgress.Assignment progress = summary.assignments().get(i);
                    boolean matches = detail.id().equals(progress.assignmentId()) && detail.concepts().stream().map(concept -> concept.id()).toList()
                            .equals(progress.concepts().stream().map(RemoteProgress.Concept::conceptId).toList());
                    if (!matches) throw BackendException.malformed("progress does not match the assignment it is for");
                    loaded.add(new Entry(detail, progress));
                }
                return new Loaded(summary.totalXp(), List.copyOf(loaded));
            });
        }).whenCompleteAsync((loaded, failure) -> {
            if (mine != ticket) return;
            if (failure != null) {
                Throwable cause = AuthException.unwrap(failure);
                state = State.FAILED;
                entries = List.of();
                totalXp = 0;
                problem = Authorized.status(cause) == 403 ? "The server does not keep student progress for this account."
                        : Authorized.status(cause) == 404 ? "This MineLedger server does not support online progress yet."
                        : cause.getMessage();
            } else {
                state = State.LOADED;
                loadedFor = user.get();
                totalXp = loaded.totalXp();
                entries = loaded.entries();
            }
            for (Runnable listener : List.copyOf(listeners)) listener.run();
        }, ownerThread);
    }
}
