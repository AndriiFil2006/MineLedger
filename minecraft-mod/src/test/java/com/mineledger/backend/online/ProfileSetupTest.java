package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.Test;
import com.mineledger.backend.online.ProfileSetup.State;

/**
 * First-login profile setup as the game drives it. The stand-in server follows the real one's rules: one
 * profile per account, the name trimmed and validated there, and a verified email that only the server
 * ever supplies.
 */
public class ProfileSetupTest {
    /** One request, waiting for the test to decide what happens to it. */
    private static final class Call {
        final String token;
        final String name;
        private final Supplier<RemoteProfile> process;
        private final CompletableFuture<RemoteProfile> future = new CompletableFuture<>();

        Call(String token, String name, Supplier<RemoteProfile> process) {
            this.token = token;
            this.name = name;
            this.process = process;
        }

        void deliver() {
            try {
                future.complete(process.get());
            } catch (RuntimeException refusal) {
                future.completeExceptionally(refusal);
            }
        }

        /** The server handles the request, but the reply never arrives. */
        void lose() {
            try {
                process.get();
            } catch (RuntimeException ignored) {
                // Lost with the reply.
            }
            future.completeExceptionally(timeout());
        }

        void drop() { future.completeExceptionally(unreachable()); }
        void fail(Throwable failure) { future.completeExceptionally(failure); }
    }

    private static final class Server implements ProfileApi {
        final Map<String, String> savedNames = new HashMap<>();
        final Map<String, String> providerNames = new HashMap<>();
        final Map<String, String> verifiedEmails = new HashMap<>();
        final ArrayDeque<Call> calls = new ArrayDeque<>();
        final List<Call> history = new ArrayList<>();
        final List<String> rejectedTokens = new ArrayList<>();

        private String user(String token) {
            if (rejectedTokens.contains(token)) throw http(401, "Not authenticated");
            return token.substring(token.indexOf(':') + 1);
        }

        private RemoteProfile view(String user) {
            Optional<String> saved = Optional.ofNullable(savedNames.get(user));
            return new RemoteProfile(saved, Optional.ofNullable(verifiedEmails.get(user)), saved.isPresent(),
                    saved.isPresent() ? Optional.empty() : Optional.ofNullable(providerNames.get(user)));
        }

        private Call add(Call call) {
            calls.add(call);
            history.add(call);
            return call;
        }

        @Override public CompletableFuture<RemoteProfile> profile(String token) {
            return add(new Call(token, null, () -> view(user(token)))).future;
        }

        @Override public CompletableFuture<RemoteProfile> saveProfile(String token, String name) {
            return add(new Call(token, name, () -> {
                String user = user(token);
                String trimmed = name.strip().replaceAll("\\s+", " ");
                if (trimmed.isEmpty()) throw http(422, "Enter a display name.");
                if (trimmed.chars().noneMatch(Character::isLetterOrDigit)) throw http(422, "A display name needs at least one letter or number.");
                savedNames.put(user, trimmed);
                return view(user);
            })).future;
        }

        Call next() { return calls.remove(); }
        List<Call> saves() { return history.stream().filter(call -> call.name != null).toList(); }
    }

    private final Server server = new Server();
    private final FakeServer.Tokens tokens = new FakeServer.Tokens(ALEX);
    private final FakeServer.OwnerThread owner = new FakeServer.OwnerThread();
    private int apiRequested;
    private int changes;
    private final ProfileSetup setup = new ProfileSetup(() -> {
        apiRequested++;
        return server;
    }, tokens, owner);

    private void settle() {
        owner.drain();
        while (!server.calls.isEmpty()) {
            server.next().deliver();
            owner.drain();
        }
    }

    private void answer(java.util.function.Consumer<Call> outcome) {
        owner.drain();
        outcome.accept(server.next());
        owner.drain();
    }

    // --- New and returning people --------------------------------------------------------------------

    @Test
    public void aNewStudentIsPromptedOnceThenSavesAndIsDone() {
        server.providerNames.put(ALEX, "Alex Rivera");
        server.verifiedEmails.put(ALEX, "alex@school.example");
        setup.addListener(() -> changes++);
        assertEquals(State.EMPTY, setup.state());
        assertFalse(setup.shouldPrompt());

        setup.open();
        assertEquals(State.LOADING, setup.state());
        assertFalse("Nobody is prompted before the server has answered", setup.shouldPrompt());
        settle();

        assertEquals(State.NEEDS_SETUP, setup.state());
        assertTrue(setup.shouldPrompt());
        RemoteProfile offered = setup.profile().orElseThrow();
        assertEquals("The sign-in service's name is what the field starts with", "Alex Rivera", offered.startingName());
        assertEquals(Optional.of("alex@school.example"), offered.verifiedEmail());
        assertEquals(Optional.empty(), offered.displayName());
        setup.prompted();
        assertFalse("Shown once per sign-in, not every time the app is opened", setup.shouldPrompt());

        setup.save("  Alex R.  ");
        assertTrue(setup.saving());
        assertEquals("Still the old state until the server answers", State.NEEDS_SETUP, setup.state());
        settle();

        assertEquals(State.READY, setup.state());
        assertFalse(setup.saving());
        assertEquals(Optional.empty(), setup.saveProblem());
        assertEquals("The server's version of the name is what is shown", Optional.of("Alex R."), setup.profile().orElseThrow().displayName());
        assertEquals("Alex R.", server.savedNames.get(ALEX));
        assertFalse(setup.shouldPrompt());
        assertEquals(List.of("Alex R."), server.saves().stream().map(call -> call.name).toList());
        assertTrue(server.history.stream().allMatch(call -> call.token.equals(tokens.current())));
        assertEquals("Loaded, saving, saved", 3, changes);
    }

    @Test
    public void aStudentNeedsNoEmailAndNoSuggestedName() {
        setup.open();
        settle();
        RemoteProfile offered = setup.profile().orElseThrow();
        assertEquals("", offered.startingName());
        assertEquals(Optional.empty(), offered.verifiedEmail());
        setup.save("Sam");
        settle();
        assertEquals(State.READY, setup.state());
        assertEquals(Optional.empty(), setup.profile().orElseThrow().verifiedEmail());
    }

    @Test
    public void aReturningPersonWhoAlreadyOnboardedIsNeverPrompted() {
        server.savedNames.put(ALEX, "Alex");
        setup.open();
        settle();
        assertEquals(State.READY, setup.state());
        assertFalse(setup.shouldPrompt());
        assertEquals(Optional.of("Alex"), setup.profile().orElseThrow().displayName());

        setup.open();
        setup.open();
        owner.drain();
        assertEquals("A profile that is known is not asked for again", 1, server.history.size());
    }

    @Test
    public void aProfileComesBackAfterARestartFromTheServerNotFromDisk() {
        setup.open();
        settle();
        setup.save("Alex");
        settle();

        ProfileSetup afterRestart = new ProfileSetup(() -> server, new FakeServer.Tokens(ALEX), owner);
        assertEquals("Nothing is remembered locally", State.EMPTY, afterRestart.state());
        afterRestart.open();
        settle();
        assertEquals(State.READY, afterRestart.state());
        assertEquals(Optional.of("Alex"), afterRestart.profile().orElseThrow().displayName());
        assertFalse(afterRestart.shouldPrompt());
    }

    @Test
    public void anOnboardedPersonCanRenameThemselves() {
        server.savedNames.put(ALEX, "Alex");
        setup.open();
        settle();
        setup.save("Alexandra");
        settle();
        assertEquals(State.READY, setup.state());
        assertEquals(Optional.of("Alexandra"), setup.profile().orElseThrow().displayName());
    }

    // --- Roles ---------------------------------------------------------------------------------------

    @Test
    public void nothingButADisplayNameCanBeSentSoNoRoleCanBeClaimed() {
        for (Method method : ProfileApi.class.getDeclaredMethods()) {
            assertTrue(method.getName() + " takes a token and at most a display name", method.getParameterCount() <= 2);
            for (Class<?> type : method.getParameterTypes()) assertEquals(String.class, type);
        }
        assertEquals("A profile carries no role and no user ID", List.of("displayName", "verifiedEmail", "onboardingCompleted", "suggestedDisplayName"),
                java.util.Arrays.stream(RemoteProfile.class.getRecordComponents()).map(component -> component.getName()).toList());
    }

    @Test
    public void aTeacherSetsUpTheSameProfileAndANameCannotMakeAnyoneATeacher() {
        // The account's role lives with the account (GET /users/me). Whatever is typed here is only ever a name.
        setup.open();
        settle();
        setup.save("Ms. Okafor (teacher)");
        settle();
        assertEquals(State.READY, setup.state());
        Call sent = server.saves().getFirst();
        assertEquals("Ms. Okafor (teacher)", sent.name);
        assertEquals(tokens.current(), sent.token);
    }

    // --- Names ---------------------------------------------------------------------------------------

    @Test
    public void namesThatAreObviouslyWrongAreCaughtBeforeAnythingIsSent() {
        setup.open();
        settle();
        setup.addListener(() -> changes++);
        Map<String, String> cases = Map.of(
                "", "Enter a display name.",
                "    ", "Enter a display name.",
                "x".repeat(41), "at most 40 characters",
                "Alex\nRivera", "line breaks or control characters");
        cases.forEach((name, expected) -> {
            setup.save(name);
            assertFalse(setup.saving());
            assertTrue(name, setup.saveProblem().orElseThrow().contains(expected));
        });
        setup.save(null);
        assertTrue(setup.saveProblem().isPresent());
        assertTrue(server.saves().isEmpty());
        assertEquals(State.NEEDS_SETUP, setup.state());
        assertEquals(cases.size() + 1, changes);
        assertEquals(Optional.empty(), ProfileSetup.nameProblem("x".repeat(40)));
        assertEquals("Counted in characters, not UTF-16 units", Optional.empty(), ProfileSetup.nameProblem("😀".repeat(40)));
    }

    @Test
    public void theServersRefusalOfANameIsShownInItsOwnWordsAndNothingChanges() {
        server.savedNames.put(ALEX, "Alex");
        setup.open();
        settle();
        setup.save("---");
        settle();
        assertEquals("A display name needs at least one letter or number.", setup.saveProblem().orElseThrow());
        assertEquals(State.READY, setup.state());
        assertEquals(Optional.of("Alex"), setup.profile().orElseThrow().displayName());
        assertEquals("Alex", server.savedNames.get(ALEX));

        setup.save("Alexandra");
        assertEquals("A new attempt clears the old explanation", Optional.empty(), setup.saveProblem());
        settle();
        assertEquals(Optional.of("Alexandra"), setup.profile().orElseThrow().displayName());

        setup.save("...");
        answer(call -> call.fail(http(422, "§cformatted\ntext")));
        assertEquals("The server's text is shown as one plain line", "cformattedtext", setup.saveProblem().orElseThrow());
        setup.dismissSaveProblem();
        assertEquals(Optional.empty(), setup.saveProblem());
    }

    // --- Duplicates and timing -----------------------------------------------------------------------

    @Test
    public void pressingSaveTwiceSendsOneRequestAndRepeatingASaveIsHarmless() {
        setup.open();
        settle();
        setup.save("Alex");
        setup.save("Alex");
        setup.save("Someone Else");
        owner.drain();
        assertEquals(1, server.saves().size());
        settle();
        assertEquals(Optional.of("Alex"), setup.profile().orElseThrow().displayName());

        setup.save("Alex");
        settle();
        assertEquals(State.READY, setup.state());
        assertEquals("Alex", server.savedNames.get(ALEX));
        assertEquals(1, server.savedNames.size());
    }

    @Test
    public void aSaveWhoseReplyIsLostCanSimplyBeSentAgain() {
        setup.open();
        settle();
        setup.save("Alex");
        answer(Call::lose);
        assertFalse(setup.saving());
        assertEquals("The game does not know yet", State.NEEDS_SETUP, setup.state());
        assertTrue(setup.saveProblem().orElseThrow().contains("did not respond in time"));
        assertTrue(setup.saveProblem().orElseThrow().contains("try again"));
        assertEquals("...although the server did save it", "Alex", server.savedNames.get(ALEX));

        setup.save("Alex");
        settle();
        assertEquals(State.READY, setup.state());
        assertEquals(1, server.savedNames.size());
    }

    @Test
    public void nothingCanBeSavedBeforeAProfileIsLoaded() {
        setup.save("Alex");
        setup.open();
        setup.save("Alex");
        owner.drain();
        assertTrue(server.saves().isEmpty());
        assertFalse(setup.saving());
    }

    // --- Failures ------------------------------------------------------------------------------------

    @Test
    public void whenTheServerCannotBeReachedNobodyIsPromptedAndNothingIsRetriedBehindTheirBack() {
        setup.addListener(() -> changes++);
        setup.open();
        answer(Call::drop);
        assertEquals(State.UNAVAILABLE, setup.state());
        assertFalse("Setup is never forced without the server", setup.shouldPrompt());
        assertEquals(Optional.empty(), setup.profile());
        assertTrue(setup.problem().orElseThrow().contains("Cannot reach the backend"));
        assertEquals(1, changes);

        setup.open();
        setup.open();
        owner.drain();
        assertEquals("open() does not hammer a server that just failed", 1, server.history.size());

        setup.forgetFailure();
        assertEquals("Forgetting a failure sends nothing by itself", 1, server.history.size());
        assertEquals(State.EMPTY, setup.state());
        setup.open();
        settle();
        assertEquals(State.NEEDS_SETUP, setup.state());
        assertTrue(setup.shouldPrompt());
    }

    @Test
    public void retryAsksAgainAfterAFailure() {
        setup.open();
        answer(call -> call.fail(timeout()));
        assertEquals(State.UNAVAILABLE, setup.state());
        setup.retry();
        assertEquals(State.LOADING, setup.state());
        settle();
        assertEquals(State.NEEDS_SETUP, setup.state());
    }

    @Test
    public void aSaveThatCannotReachTheServerKeepsEverythingAndCanBeRetried() {
        setup.open();
        settle();
        setup.save("Alex");
        answer(Call::drop);
        assertEquals(State.NEEDS_SETUP, setup.state());
        assertTrue(setup.profile().isPresent());
        assertTrue(setup.saveProblem().orElseThrow().startsWith("Your profile was not saved: Cannot reach the backend"));
        assertNull(server.savedNames.get(ALEX));

        setup.save("Alex");
        settle();
        assertEquals(State.READY, setup.state());
    }

    @Test
    public void anOlderServerWithoutProfilesIsExplainedAndPromptsNobody() {
        setup.open();
        answer(call -> call.fail(http(404, "Not Found")));
        assertEquals(State.UNAVAILABLE, setup.state());
        assertTrue(setup.problem().orElseThrow().contains("does not support profiles yet"));
        assertFalse(setup.shouldPrompt());
    }

    @Test
    public void aDisabledAccountIsToldSo() {
        setup.open();
        answer(call -> call.fail(http(403, "This account is disabled")));
        assertEquals(State.UNAVAILABLE, setup.state());
        assertTrue(setup.problem().orElseThrow().contains("refused this account"));
    }

    // --- Sign-in sessions ----------------------------------------------------------------------------

    @Test
    public void anExpiredAccessTokenIsRenewedOnceForLoadingAndForSaving() {
        server.rejectedTokens.add(tokens.current());
        setup.open();
        settle();
        assertEquals(State.NEEDS_SETUP, setup.state());
        assertEquals(1, tokens.renewals);

        server.rejectedTokens.add(tokens.current());
        setup.save("Alex");
        settle();
        assertEquals(State.READY, setup.state());
        assertEquals(2, tokens.renewals);
        assertEquals("The same name is sent again, unchanged", List.of("Alex", "Alex"), server.saves().stream().map(call -> call.name).toList());
    }

    @Test
    public void aSignInThatHasEndedIsReportedAndSavesNothing() {
        setup.open();
        settle();
        server.rejectedTokens.add(tokens.current());
        tokens.renewalFails = true;
        setup.save("Alex");
        settle();
        assertFalse(setup.saving());
        assertTrue(setup.saveProblem().orElseThrow().contains("sign-in has expired"));
        assertNull(server.savedNames.get(ALEX));

        // The account is gone now; the screen clears the profile, and nothing more is asked.
        int requests = server.history.size();
        setup.open();
        owner.drain();
        assertEquals(State.EMPTY, setup.state());
        assertEquals(requests, server.history.size());
    }

    @Test
    public void aServerThatKeepsRejectingTheTokenIsNotAskedForever() {
        setup.open();
        owner.drain();
        server.next().fail(http(401, "Not authenticated"));
        owner.drain();
        server.next().fail(http(401, "Not authenticated"));
        owner.drain();
        assertEquals(State.UNAVAILABLE, setup.state());
        assertTrue(setup.problem().orElseThrow().contains("sign-in has expired"));
        assertEquals(2, server.history.size());
    }

    // --- Isolation -----------------------------------------------------------------------------------

    @Test
    public void onePersonsProfileIsNeverShownOrSavedForAnother() {
        server.savedNames.put(ALEX, "Alex");
        server.verifiedEmails.put(ALEX, "alex@school.example");
        setup.open();
        settle();
        assertEquals(Optional.of("Alex"), setup.profile().orElseThrow().displayName());

        tokens.userId = SAM;
        assertFalse(setup.shouldPrompt());
        setup.save("Hijacked");
        owner.drain();
        assertTrue("A save for a profile loaded as someone else is not sent", server.saves().isEmpty());

        setup.open();
        assertEquals("Cleared at once, before Sam's own profile arrives", Optional.empty(), setup.profile());
        assertEquals(State.LOADING, setup.state());
        settle();
        assertEquals(State.NEEDS_SETUP, setup.state());
        assertEquals(Optional.empty(), setup.profile().orElseThrow().verifiedEmail());
        assertTrue("Sam has not been asked yet, whatever Alex did", setup.shouldPrompt());
        setup.save("Sam");
        settle();
        assertEquals(Map.of(ALEX, "Alex", SAM, "Sam"), server.savedNames);
    }

    @Test
    public void anAnswerThatArrivesAfterSigningOutIsDropped() {
        setup.addListener(() -> changes++);
        setup.open();
        setup.clear();
        settle();
        assertEquals(State.EMPTY, setup.state());
        assertEquals(Optional.empty(), setup.profile());
        assertEquals(0, changes);

        setup.open();
        settle();
        setup.save("Alex");
        tokens.userId = null;
        setup.clear();
        settle();
        assertEquals(State.EMPTY, setup.state());
        assertFalse(setup.saving());
    }

    // --- Offline -------------------------------------------------------------------------------------

    @Test
    public void withNobodySignedInNothingIsAskedAndNoConnectionIsEvenCreated() {
        tokens.userId = null;
        setup.open();
        setup.retry();
        setup.forgetFailure();
        setup.save("Alex");
        owner.drain();
        assertEquals(State.EMPTY, setup.state());
        assertFalse(setup.shouldPrompt());
        assertEquals("Offline practice never builds an HTTP client through this class", 0, apiRequested);
        assertTrue(server.history.isEmpty());
    }

    @Test
    public void profileCodeKnowsNothingAboutLocalProgressFilesOrMinecraft() throws Exception {
        Path sources = Path.of("src", "main", "java", "com", "mineledger", "backend", "online");
        for (String file : List.of("ProfileSetup.java", "ProfileApi.java", "RemoteProfile.java")) {
            String source = Files.readString(sources.resolve(file), StandardCharsets.UTF_8);
            for (String forbidden : List.of("com.mineledger.progress", "com.mineledger.accounting", "com.mineledger.education",
                    "net.minecraft", "java.nio.file", "java.io.", "LOGGER", "System.out")) {
                assertFalse(file + " must not mention " + forbidden, source.contains(forbidden));
            }
        }
    }
}
