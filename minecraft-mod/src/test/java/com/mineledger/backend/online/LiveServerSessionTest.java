package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import com.mineledger.backend.BackendClient;
import com.mineledger.backend.BackendConfig;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.RemoteCurriculumBrowser.AssignmentPreview;
import com.mineledger.backend.online.OnlineAssignmentSession.Phase;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;

/**
 * The real client against a real, running MineLedger server: optional, and skipped unless asked for.
 *
 * <p>Set {@code MINELEDGER_LIVE_URL} to the server and {@code MINELEDGER_LIVE_TOKEN} to an access token for
 * a student who has no progress yet (see backend/PROGRESS.md, "Trying it through FastAPI"). It then plays
 * Assignment 2.1 through {@link OnlineAssignmentSession} exactly as the game does, and checks what the
 * server recorded. Only this test knows the answers; it reads them from the bundled curriculum.
 */
public class LiveServerSessionTest {
    private static final String URL = System.getenv("MINELEDGER_LIVE_URL");
    private static final String TOKEN = System.getenv("MINELEDGER_LIVE_TOKEN");

    private final FakeServer.Rules answers = new FakeServer.Rules();
    private final PendingSubmission.Store store = PendingSubmission.Store.inMemory();
    private BackendClient client;
    private ExecutorService clientThread;
    private TokenSource tokens;
    private AssignmentPreview content;

    @Before
    public void connect() throws Exception {
        assumeTrue("Set MINELEDGER_LIVE_URL and MINELEDGER_LIVE_TOKEN to run against a live server", URL != null && TOKEN != null);
        client = new BackendClient(new BackendConfig(BackendConfig.Mode.BACKEND, URI.create(URL), Duration.ofSeconds(3), Duration.ofSeconds(10)));
        clientThread = Executors.newSingleThreadExecutor();
        String userId = client.me(TOKEN).get(15, TimeUnit.SECONDS).id();
        tokens = new TokenSource() {
            @Override public Optional<String> userId() { return Optional.of(userId); }
            @Override public CompletableFuture<String> accessToken() { return CompletableFuture.completedFuture(TOKEN); }
            @Override public CompletableFuture<String> renewedAccessToken() { return CompletableFuture.completedFuture(TOKEN); }
        };
        content = AssignmentPreview.assemble(ASSIGNMENT, client.assignment(ASSIGNMENT).get(15, TimeUnit.SECONDS),
                List.of(client.concept(FIRST).get(15, TimeUnit.SECONDS), client.concept(SECOND).get(15, TimeUnit.SECONDS)),
                client.assignmentQuestions(ASSIGNMENT).get(15, TimeUnit.SECONDS));
    }

    @After
    public void disconnect() {
        if (client != null) client.close();
        if (clientThread != null) clientThread.shutdownNow();
    }

    private <T> T onClientThread(Supplier<T> action) throws Exception {
        return CompletableFuture.supplyAsync(action, clientThread).get(15, TimeUnit.SECONDS);
    }

    private void run(Runnable action) throws Exception {
        onClientThread(() -> {
            action.run();
            return null;
        });
    }

    private void await(OnlineAssignmentSession session, Phase expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (onClientThread(session::phase) == expected) return;
            Thread.sleep(20);
        }
        fail("Still " + onClientThread(session::phase) + " (" + onClientThread(session::message) + "), expected " + expected);
    }

    private OnlineAssignmentSession open(boolean recharge, Phase expected) throws Exception {
        OnlineAssignmentSession session = new OnlineAssignmentSession(content, recharge, () -> client, tokens, store, clientThread);
        run(session::open);
        await(session, expected);
        return session;
    }

    private SubmissionResult answer(OnlineAssignmentSession session, boolean correct) throws Exception {
        run(() -> {
            String question = session.question().orElseThrow().id();
            session.select(correct ? answers.correctOption(question) : answers.wrongOption(question));
            session.submit();
        });
        await(session, Phase.FEEDBACK);
        return onClientThread(() -> session.result().orElseThrow());
    }

    private List<String> bars(OnlineAssignmentSession session) throws Exception {
        return onClientThread(() -> session.progress().orElseThrow().concepts().stream()
                .map(concept -> concept.correctAnswers() + "/" + concept.requiredCorrectAnswers()).toList());
    }

    @Test
    public void aStudentCompletesAssignmentTwoPointOneAgainstTheRealServer() throws Exception {
        assertTrue("The live server ties questions to a content revision", content.revision().isPresent());
        OnlineAssignmentSession session = open(false, Phase.QUESTION);
        assertEquals("This test needs a student with no progress yet", List.of("0/2", "0/2"), bars(session));
        assertEquals(0, (int) onClientThread(session::totalXp));

        SubmissionResult wrong = answer(session, false);
        assertFalse(wrong.correct());
        assertFalse(wrong.feedback().isBlank());
        assertEquals(List.of("0/2", "0/2"), bars(session));
        run(session::continueAfterFeedback);

        SubmissionResult first = answer(session, true);
        assertTrue(first.creditEarned());
        assertEquals(List.of("1/2", "0/2"), bars(session));
        run(session::continueAfterFeedback);

        SubmissionResult second = answer(session, true);
        assertTrue(second.conceptCompleted());
        assertEquals(20, second.xpAwarded());
        assertEquals(List.of("2/2", "0/2"), bars(session));
        run(session::continueAfterFeedback);
        assertEquals(SECOND, onClientThread(() -> session.displayedConcept().orElseThrow().id()));

        answer(session, true);
        run(session::continueAfterFeedback);
        SubmissionResult last = answer(session, true);
        assertEquals(40, last.totalXp());
        run(session::continueAfterFeedback);
        assertEquals(Phase.COMPLETED, onClientThread(session::phase));
        assertEquals(List.of("2/2", "2/2"), bars(session));

        // A retry of the very same attempt changes nothing: the server replays it.
        SubmissionResult replay = client.submit(TOKEN, last.questionId(), last.selectedOptionId().orElseThrow(), "live-test-replay-key-0001",
                false, content.revision()).get(15, TimeUnit.SECONDS);
        assertFalse("A new key on a completed concept is a new attempt that earns nothing", replay.creditEarned());
        SubmissionResult again = client.submit(TOKEN, last.questionId(), last.selectedOptionId().orElseThrow(), "live-test-replay-key-0001",
                false, content.revision()).get(15, TimeUnit.SECONDS);
        assertTrue(again.replayed());
        assertEquals(40, again.totalXp());

        // "Restart": nothing kept in memory. The server still has it all.
        OnlineAssignmentSession afterRestart = open(false, Phase.COMPLETED);
        assertEquals(List.of("2/2", "2/2"), bars(afterRestart));
        assertEquals(40, (int) onClientThread(afterRestart::totalXp));
        assertEquals(40, client.progress(TOKEN).get(15, TimeUnit.SECONDS).totalXp());

        // Recharge: graded and explained, never rewarded.
        OnlineAssignmentSession recharge = open(true, Phase.QUESTION);
        SubmissionResult practice = answer(recharge, true);
        assertTrue(practice.recharge());
        assertTrue(practice.correct());
        assertEquals(0, practice.xpAwarded());
        assertFalse(practice.creditEarned());
        assertEquals(40, client.progress(TOKEN).get(15, TimeUnit.SECONDS).totalXp());
        assertEquals(List.of("2/2", "2/2"), bars(recharge));

        // The server refuses what the client must never be able to do.
        BackendException noToken = BackendException.from(client.progress("not-a-token").handle((value, failure) -> failure).get(15, TimeUnit.SECONDS));
        assertEquals(401, noToken.status());
        BackendException stale = BackendException.from(client.submit(TOKEN, SHOVELS, answers.correctOption(SHOVELS), "live-test-stale-rev-00001",
                true, Optional.of("0".repeat(64))).handle((value, failure) -> failure).get(15, TimeUnit.SECONDS));
        assertEquals(409, stale.status());
        assertTrue(stale.detail().orElseThrow().contains("content changed"));
    }
}
