package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.online.OnlineAssignmentSession.Phase;
import com.mineledger.backend.online.OnlineAssignmentSession.Trouble;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;

/**
 * Online assignments against a stand-in server that follows the real server's rules. The server's replies,
 * and every turn of the client thread, happen only when a test says so.
 */
public class OnlineAssignmentSessionTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final FakeServer.Rules server = new FakeServer.Rules();
    private final FakeServer.Api api = new FakeServer.Api(server);
    private final FakeServer.Tokens tokens = new FakeServer.Tokens(ALEX);
    private final FakeServer.OwnerThread owner = new FakeServer.OwnerThread();
    private PendingSubmission.Store store = PendingSubmission.Store.inMemory();
    private final List<BackendException> reportedFailures = new ArrayList<>();
    private int changes;
    private OnlineAssignmentSession session;

    private OnlineAssignmentSession newSession(boolean recharge) { return newSession(recharge, tokens); }

    private OnlineAssignmentSession newSession(boolean recharge, FakeServer.Tokens account) {
        OnlineAssignmentSession created = new OnlineAssignmentSession(content(), recharge, () -> api, account, store, owner);
        created.addListener(() -> changes++);
        created.setFailureListener(reportedFailures::add);
        return created;
    }

    /** Opens the assignment and lets the progress load arrive. */
    private void open(boolean recharge) {
        session = newSession(recharge);
        session.open();
        settle();
    }

    /** Delivers every outstanding request and runs the client thread until nothing is left to do. */
    private void settle() {
        owner.drain();
        while (!api.calls.isEmpty()) {
            api.next().deliver();
            owner.drain();
        }
    }

    private String shown() { return session.question().orElseThrow().id(); }

    private void choose(boolean correct) {
        session.select(correct ? server.correctOption(shown()) : server.wrongOption(shown()));
    }

    /** Chooses and submits an answer to the shown question and waits for the server's verdict. */
    private SubmissionResult answerShown(boolean correct) {
        choose(correct);
        session.submit();
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        return session.result().orElseThrow();
    }

    private List<String> bars() {
        return session.progress().orElseThrow().concepts().stream()
                .map(concept -> concept.correctAnswers() + "/" + concept.requiredCorrectAnswers()).toList();
    }

    private void completeAssignment() {
        open(false);
        for (int i = 0; i < 4; i++) {
            answerShown(true);
            session.continueAfterFeedback();
        }
        assertEquals(Phase.COMPLETED, session.phase());
    }

    // --- Opening -------------------------------------------------------------------------------------

    @Test
    public void openingLoadsServerProgressAndShowsTheFirstQuestionOfTheCurrentConcept() {
        session = newSession(false);
        assertEquals(Phase.LOADING, session.phase());
        assertTrue("Nothing is requested until the screen opens the session", api.history.isEmpty());
        session.open();
        assertEquals(Phase.LOADING, session.phase());
        assertEquals("progress", api.calls.peek().kind);
        assertEquals(tokens.current(), api.calls.peek().token);
        api.next().deliver();
        assertEquals("The answer waits for the client thread", Phase.LOADING, session.phase());
        owner.drain();

        assertEquals(Phase.QUESTION, session.phase());
        assertEquals(SHOVELS, shown());
        assertEquals(FIRST, session.displayedConcept().orElseThrow().id());
        assertEquals(List.of("0/2", "0/2"), bars());
        assertEquals(0, session.totalXp());
        assertEquals(Optional.empty(), session.selectedOptionId());
        assertFalse(session.answerLocked());
        assertTrue(api.submissions().isEmpty());
        assertTrue(changes > 0);
    }

    @Test
    public void questionsShownHaveNoPlaceForAnAnswerKeyOrExplanation() {
        open(false);
        assertEquals(6, session.content().questions().size());
        List<String> fields = Stream.of(com.mineledger.backend.RemoteCurriculum.Question.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList();
        assertEquals(List.of("id", "conceptId", "prompt", "difficulty", "options"), fields);
        List<String> optionFields = Stream.of(session.question().orElseThrow().options().getFirst().getClass().getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList();
        assertEquals(List.of("id", "text"), optionFields);
        assertTrue("The explanation only exists after the server has graded an answer", session.result().isEmpty());
    }

    @Test
    public void progressAlreadyOnTheServerDecidesWhereTheStudentContinues() {
        String key = "earlier-device-key-0001";
        server.submit(ALEX, SHOVELS, server.correctOption(SHOVELS), key, false, Optional.empty());
        server.submit(ALEX, BOOKS, server.wrongOption(BOOKS), key + "b", false, Optional.empty());
        open(false);
        assertEquals(List.of("1/2", "0/2"), bars());
        assertEquals("The credited question is skipped and the unseen one comes first", LANTERNS, shown());
    }

    @Test
    public void anAssignmentTheServerDoesNotOfferCannotBeStarted() {
        server.assignmentAvailable = false;
        open(false);
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.message().orElseThrow().contains("not available on the server"));
        assertTrue(session.canRetry());
        assertTrue(session.question().isEmpty());

        server.assignmentAvailable = true;
        session.retry();
        settle();
        assertEquals(Phase.QUESTION, session.phase());
    }

    @Test
    public void aFailedLoadShowsNothingAndCanBeRetried() {
        session = newSession(false);
        session.open();
        api.next().drop();
        owner.drain();
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.canRetry());
        assertTrue(session.progress().isEmpty());
        assertEquals("The connection manager is told", 1, reportedFailures.size());

        session.retry();
        assertEquals(Phase.LOADING, session.phase());
        settle();
        assertEquals(Phase.QUESTION, session.phase());
    }

    @Test
    public void malformedOrMismatchedProgressIsRefusedRatherThanShown() {
        session = newSession(false);
        session.open();
        api.next().fail(BackendException.malformed("the progress has invalid content"));
        owner.drain();
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.canRetry());

        session.retry();
        RemoteProgress.Assignment real = server.progress(ALEX);
        RemoteProgress.Assignment otherConcepts = new RemoteProgress.Assignment(ASSIGNMENT, real.status(), 0, 1, 0,
                Optional.of(FIRST), real.concepts().subList(0, 1));
        api.<RemoteProgress.Summary>next().answer(new RemoteProgress.Summary(0, List.of(otherConcepts)));
        owner.drain();
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.message().orElseThrow().contains("content on the server has changed"));
        assertFalse("Reloading the same content cannot fix it", session.canRetry());
        assertTrue(session.question().isEmpty());
    }

    @Test
    public void anAccountTheServerRefusesCannotOpenAssignments() {
        session = newSession(false);
        session.open();
        api.next().fail(http(403, "You do not have permission to use this resource"));
        owner.drain();
        assertEquals(Phase.FAILED, session.phase());
        assertFalse(session.canRetry());
        assertTrue(session.message().orElseThrow().contains("does not allow this account"));
    }

    // --- Submitting ----------------------------------------------------------------------------------

    @Test
    public void aCorrectAnswerIsGradedByTheServerAndEarnsACredit() {
        open(false);
        choose(true);
        assertEquals(Phase.QUESTION, session.phase());
        session.submit();
        assertEquals(Phase.SUBMITTING, session.phase());
        assertTrue(session.answerLocked());

        FakeServer.Call<?> call = api.calls.peek();
        assertEquals(SHOVELS, call.questionId);
        assertEquals(server.correctOption(SHOVELS), call.optionId);
        assertFalse(call.recharge);
        assertTrue("A UUID idempotency key", call.key.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
        assertEquals(content().revision(), call.revision);
        assertEquals(tokens.current(), call.token);

        settle();
        SubmissionResult result = session.result().orElseThrow();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertTrue(result.correct());
        assertTrue(result.creditEarned());
        assertFalse(result.conceptCompleted());
        assertFalse(result.feedback().isBlank());
        assertEquals(List.of("1/2", "0/2"), bars());
        assertEquals(0, session.totalXp());
        assertFalse(session.answerLocked());
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    @Test
    public void anIncorrectAnswerShowsTheServersExplanationAndEarnsNothing() {
        open(false);
        SubmissionResult result = answerShown(false);
        assertFalse(result.correct());
        assertFalse(result.creditEarned());
        assertEquals(0, result.xpAwarded());
        assertFalse(result.feedback().isBlank());
        assertEquals(List.of("0/2", "0/2"), bars());
        assertEquals(SHOVELS, shown());
        assertEquals("The chosen answer stays visible with the feedback", Optional.of(server.wrongOption(SHOVELS)), session.selectedOptionId());

        session.continueAfterFeedback();
        assertEquals("A missed question is not repeated at once", BOOKS, shown());
        assertEquals(Optional.empty(), session.selectedOptionId());
        assertTrue(session.result().isEmpty());
    }

    @Test
    public void missedQuestionsRotateUntilTheConceptIsMastered() {
        open(false);
        List<String> order = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            order.add(shown());
            answerShown(false);
            session.continueAfterFeedback();
        }
        assertEquals(List.of(SHOVELS, BOOKS, LANTERNS, SHOVELS, BOOKS, LANTERNS, SHOVELS), order);
        assertEquals(List.of("0/2", "0/2"), bars());

        assertEquals(BOOKS, shown());
        answerShown(true);
        session.continueAfterFeedback();
        assertEquals("The credited question drops out; the rotation restarts as the offline client's does", SHOVELS, shown());
        answerShown(false);
        session.continueAfterFeedback();
        assertEquals(LANTERNS, shown());
        answerShown(false);
        session.continueAfterFeedback();
        assertEquals("BOOKS is never shown again", SHOVELS, shown());
    }

    @Test
    public void twoDistinctCorrectAnswersCompleteTheConceptForTwentyServerXpOnce() {
        open(false);
        answerShown(true);
        session.continueAfterFeedback();
        SubmissionResult second = answerShown(true);
        assertTrue(second.conceptCompleted());
        assertEquals(20, second.xpAwarded());
        assertEquals(20, session.totalXp());
        assertEquals(List.of("2/2", "0/2"), bars());
        assertTrue(session.progress().orElseThrow().concepts().get(0).completed());
        assertEquals("Feedback is still about the question just answered", FIRST, session.displayedConcept().orElseThrow().id());

        session.continueAfterFeedback();
        assertEquals("The next concept is now playable", SECOND, session.displayedConcept().orElseThrow().id());
        assertEquals(SETTLEMENT, shown());
        assertEquals(20, server.totalXp(ALEX));
    }

    @Test
    public void aSignedInStudentCompletesAssignmentTwoPointOne() {
        completeAssignment();
        assertEquals(List.of("2/2", "2/2"), bars());
        assertEquals(40, session.totalXp());
        assertEquals(40, server.totalXp(ALEX));
        assertEquals(4, server.attempts(ALEX));
        assertTrue(session.question().isEmpty());
        assertTrue(session.progress().orElseThrow().completed());
        assertEquals("One attempt per submission, each with its own key", 4,
                api.submissions().stream().map(call -> call.key).distinct().count());
    }

    @Test
    public void submitIsIgnoredWithoutASelectionAndWhileOneIsPending() {
        open(false);
        session.submit();
        assertTrue(api.submissions().isEmpty());
        session.select("not-an-option-of-this-question");
        assertEquals(Optional.empty(), session.selectedOptionId());

        choose(true);
        session.submit();
        session.submit();
        session.submit();
        assertEquals("Pressing Submit repeatedly sends one attempt", 1, api.submissions().size());

        String locked = session.selectedOptionId().orElseThrow();
        session.select(server.wrongOption(SHOVELS));
        assertEquals("The answer cannot be changed while its outcome is unresolved", locked, session.selectedOptionId().orElseThrow());
        session.continueAfterFeedback();
        session.retry();
        assertEquals(Phase.SUBMITTING, session.phase());
        assertEquals(1, api.submissions().size());
        settle();
        assertEquals(1, server.attempts(ALEX));
    }

    @Test
    public void theClientNeverSendsAVerdictXpOrUserId() throws Exception {
        for (var method : ProgressApi.class.getDeclaredMethods()) {
            List<String> parameters = Stream.of(method.getParameters()).map(parameter -> parameter.getType().getSimpleName()).toList();
            assertFalse(method.getName(), parameters.contains("int") || parameters.contains("Integer"));
        }
        assertEquals("token, question, option, key, recharge, revision: nothing else can be asserted", 6,
                ProgressApi.class.getMethod("submit", String.class, String.class, String.class, String.class, boolean.class, Optional.class).getParameterCount());
    }

    // --- Expired and rejected tokens -----------------------------------------------------------------

    @Test
    public void anExpiredTokenIsRenewedAndTheSameAttemptIsSentAgainWithTheSameKey() {
        open(false);
        api.rejectedTokens.add(tokens.current());
        String expired = tokens.current();
        choose(true);
        session.submit();
        settle();

        assertEquals(Phase.FEEDBACK, session.phase());
        assertEquals(1, tokens.renewals);
        List<FakeServer.Call<?>> sent = api.submissions();
        assertEquals(2, sent.size());
        assertEquals(expired, sent.get(0).token);
        assertNotEquals(expired, sent.get(1).token);
        assertEquals("The retry is the same attempt", sent.get(0).key, sent.get(1).key);
        assertEquals(1, server.attempts(ALEX));
        assertTrue(session.result().orElseThrow().creditEarned());
    }

    @Test
    public void aSignInThatCannotBeRenewedKeepsTheAnswerUntilTheStudentSignsInAgain() {
        open(false);
        api.rejectedTokens.add(tokens.current());
        tokens.renewalFails = true;
        choose(true);
        session.submit();
        settle();

        assertEquals(Phase.UNRESOLVED, session.phase());
        assertEquals(Trouble.SIGN_IN_NEEDED, session.trouble());
        assertTrue(session.message().orElseThrow().contains("press Retry once you are signed in"));
        assertTrue(session.answerLocked());
        PendingSubmission kept = store.load(ALEX).orElseThrow();
        assertEquals(0, server.attempts(ALEX));

        // The student signs in again (Settings), comes back and presses Retry.
        tokens.userId = ALEX;
        tokens.renewalFails = false;
        tokens.issued = 7;
        session.retry();
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertEquals(kept.idempotencyKey(), api.submissions().getLast().key);
        assertEquals(1, server.attempts(ALEX));
    }

    @Test
    public void aSignInServiceThatCannotBeReachedIsOutcomeUnknownNotASignInProblem() {
        open(false);
        api.rejectedTokens.add(tokens.current());
        tokens.providerUnreachable = true;
        choose(true);
        session.submit();
        settle();

        assertEquals(Phase.UNRESOLVED, session.phase());
        assertEquals("The student is still signed in", Trouble.OUTCOME_UNKNOWN, session.trouble());
        assertEquals(OnlineAssignmentSession.OUTCOME_UNKNOWN, session.message().orElseThrow());
        assertEquals(Optional.of(ALEX), tokens.userId());
        PendingSubmission kept = store.load(ALEX).orElseThrow();

        tokens.providerUnreachable = false;
        session.retry();
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertEquals(kept.idempotencyKey(), api.submissions().getLast().key);
        assertEquals(1, server.attempts(ALEX));
    }

    @Test
    public void aRejectedSignInNeverClaimsTheAnswerWasNotRecorded() {
        // An earlier send of the same answer may have reached the server before the sign-in stopped working.
        assertFalse(OnlineAssignmentSession.SIGN_IN_NEEDED.contains("not recorded"));
        assertTrue(OnlineAssignmentSession.SIGN_IN_NEEDED.contains("cannot be counted twice"));
    }

    @Test
    public void aTokenRejectedTwiceLeavesTheAnswerSavedAndAsksForSignIn() {
        open(false);
        api.rejectedTokens.add("token-1:" + ALEX);
        api.rejectedTokens.add("token-2:" + ALEX);
        choose(false);
        session.submit();
        settle();
        assertEquals(Phase.UNRESOLVED, session.phase());
        assertEquals(Trouble.SIGN_IN_NEEDED, session.trouble());
        assertEquals(OnlineAssignmentSession.SIGN_IN_NEEDED, session.message().orElseThrow());
        assertEquals("Only one renewal is attempted", 1, tokens.renewals);
        assertTrue(store.load(ALEX).isPresent());
    }

    @Test
    public void aSignedOutStudentCannotSubmit() {
        open(false);
        choose(true);
        tokens.userId = null;
        session.submit();
        assertEquals(Phase.QUESTION, session.phase());
        assertTrue(session.notice().orElseThrow().contains("signed out"));
        assertTrue(api.submissions().isEmpty());
        assertFalse(session.answerLocked());
    }

    // --- Uncertain outcomes --------------------------------------------------------------------------

    @Test
    public void aLostReplyIsOutcomeUnknownAndTheRetryReturnsTheOriginalResultWithoutASecondAttempt() {
        open(false);
        answerShown(true);
        session.continueAfterFeedback();
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        api.next().lose(); // The server recorded the answer and completed the concept; the reply timed out.
        owner.drain();

        assertEquals(Phase.UNRESOLVED, session.phase());
        assertEquals(Trouble.OUTCOME_UNKNOWN, session.trouble());
        assertEquals(OnlineAssignmentSession.OUTCOME_UNKNOWN, session.message().orElseThrow());
        assertTrue(session.canRetry());
        assertEquals("Nothing is assumed: the screen still shows what it last knew", List.of("1/2", "0/2"), bars());
        assertEquals(0, session.totalXp());
        assertEquals(20, server.totalXp(ALEX));
        assertEquals(key, store.load(ALEX).orElseThrow().idempotencyKey());
        assertEquals(1, reportedFailures.size());

        // Nothing new can be attempted until this one is settled.
        String locked = session.selectedOptionId().orElseThrow();
        session.select(server.wrongOption(shown()));
        session.submit();
        session.continueAfterFeedback();
        assertEquals(locked, session.selectedOptionId().orElseThrow());
        assertEquals(2, api.submissions().size());

        session.retry();
        assertEquals(Phase.SUBMITTING, session.phase());
        assertEquals("Retry keeps the key", key, api.calls.peek().key);
        settle();
        SubmissionResult result = session.result().orElseThrow();
        assertTrue(result.replayed());
        assertTrue("The original reward is reported", result.conceptCompleted());
        assertEquals(20, result.xpAwarded());
        assertEquals(20, session.totalXp());
        assertEquals(20, server.totalXp(ALEX));
        assertEquals("Still two attempts on the server", 2, server.attempts(ALEX));
        assertEquals(List.of("2/2", "0/2"), bars());
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    @Test
    public void aRequestThatNeverArrivedIsRecordedOnceWhenRetried() {
        open(false);
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        api.next().drop();
        owner.drain();
        assertEquals(Trouble.OUTCOME_UNKNOWN, session.trouble());
        assertEquals(0, server.attempts(ALEX));

        for (int i = 0; i < 3; i++) {
            session.retry();
            api.next().drop();
            owner.drain();
            assertEquals(Phase.UNRESOLVED, session.phase());
        }
        session.retry();
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertFalse(session.result().orElseThrow().replayed());
        assertEquals(1, server.attempts(ALEX));
        assertEquals("Five sends, one key", List.of(key), api.submissions().stream().map(call -> call.key).distinct().toList());
    }

    @Test
    public void serverErrorsAndUnreadableRepliesAreAlsoOutcomeUnknown() {
        for (BackendException failure : List.of(http(500, "Internal Server Error"), http(502, "Bad Gateway"), http(503, "busy"),
                BackendException.malformed("the submission result is not valid JSON"), timeout(), unreachable())) {
            open(false);
            choose(true);
            session.submit();
            api.next().fail(failure);
            owner.drain();
            assertEquals(failure.getMessage(), Phase.UNRESOLVED, session.phase());
            assertEquals(Trouble.OUTCOME_UNKNOWN, session.trouble());
            assertTrue(store.load(ALEX).isPresent());
            store.clear(ALEX);
        }
    }

    @Test
    public void aResultForADifferentAnswerIsNotAccepted() {
        open(false);
        choose(true);
        session.submit();
        SubmissionResult other = server.submit(ALEX, BOOKS, server.correctOption(BOOKS), "some-other-attempt-key-1", false, Optional.empty());
        api.<SubmissionResult>next().answer(other);
        owner.drain();
        assertEquals(Phase.UNRESOLVED, session.phase());
        assertEquals(Trouble.OUTCOME_UNKNOWN, session.trouble());
        assertEquals(List.of("0/2", "0/2"), bars());
        assertTrue(store.load(ALEX).isPresent());
    }

    // --- Navigation and restart ----------------------------------------------------------------------

    @Test
    public void aReplyThatArrivesAfterTheScreenClosedIsIgnoredAndReconciledOnReturn() {
        open(false);
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        int before = changes;
        session.close(); // For example, the student opened the lesson or left the assignment.
        api.next().deliver();
        owner.drain();
        assertEquals("A closed screen is not touched", before, changes);
        assertEquals(Phase.SUBMITTING, session.phase());
        assertTrue(session.result().isEmpty());
        assertEquals(key, store.load(ALEX).orElseThrow().idempotencyKey());

        session.open();
        assertEquals(key, api.calls.peek().key);
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertTrue(session.result().orElseThrow().replayed());
        assertEquals(1, server.attempts(ALEX));
        assertEquals(List.of("1/2", "0/2"), bars());
    }

    @Test
    public void reopeningTheAssignmentSettlesTheUnknownAnswerBeforeAnythingElse() {
        open(false);
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        String option = api.calls.peek().optionId;
        api.next().lose();
        owner.drain();
        session.close();

        // A brand-new screen and session, as after leaving to the desktop and coming back.
        session = newSession(false);
        session.open();
        api.next().deliver(); // progress
        owner.drain();
        assertEquals("Reconciling comes first", Phase.SUBMITTING, session.phase());
        assertEquals(SHOVELS, shown());
        assertEquals(Optional.of(option), session.selectedOptionId());
        assertTrue(session.answerLocked());
        assertEquals(key, api.calls.peek().key);
        session.select(server.wrongOption(SHOVELS));
        session.submit();
        assertEquals(Optional.of(option), session.selectedOptionId());

        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertTrue(session.result().orElseThrow().replayed());
        assertEquals(1, server.attempts(ALEX));
        session.continueAfterFeedback();
        assertEquals(BOOKS, shown());
    }

    @Test
    public void aPendingAnswerSurvivesAGameRestartWithoutAnyToken() throws Exception {
        Path game = folder.getRoot().toPath();
        store = PendingSubmission.Store.files(game);
        open(false);
        answerShown(true);
        session.continueAfterFeedback();
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        api.next().lose();
        owner.drain();

        Path file = game.resolve("mineledger").resolve("pending").resolve(ALEX + ".json");
        String saved = Files.readString(file);
        assertTrue(saved.contains(key));
        assertFalse("No access or refresh token is ever written", saved.contains("token"));
        assertFalse(saved.contains(tokens.current()));
        assertFalse("Not in the local practice save", Files.exists(game.resolve("mineledger").resolve("progress")));

        // The game restarts: nothing in memory, a new store reading the same directory, a new token.
        store = PendingSubmission.Store.files(game);
        tokens.issued = 3;
        session = newSession(false);
        session.open();
        settle();
        assertEquals(Phase.FEEDBACK, session.phase());
        assertEquals(key, api.submissions().getLast().key);
        assertTrue(session.result().orElseThrow().conceptCompleted());
        assertEquals(20, session.totalXp());
        assertEquals(2, server.attempts(ALEX));
        assertFalse(Files.exists(file));
    }

    @Test
    public void afterARestartACompletedAssignmentShowsTheSameServerProgress() {
        completeAssignment();
        session.close();
        store = PendingSubmission.Store.inMemory();
        open(false);
        assertEquals(Phase.COMPLETED, session.phase());
        assertEquals(List.of("2/2", "2/2"), bars());
        assertEquals(40, session.totalXp());
        assertEquals("Opening again submits nothing", 4, api.submissions().size());
        assertEquals(40, server.totalXp(ALEX));
    }

    @Test
    public void aPendingAnswerFromAnotherAssignmentIsSettledWithoutBeingShown() throws Exception {
        store.save(new PendingSubmission(ALEX, "some.other_assignment", "other.question", "other.option", false,
                "pending-from-elsewhere-01", Optional.empty()));
        session = newSession(false);
        session.open();
        api.next().deliver();
        owner.drain();
        assertEquals(Phase.SUBMITTING, session.phase());
        assertTrue(session.question().isEmpty());
        api.next().deliver(); // The stand-in server has no such question: a definite refusal.
        settle();
        assertEquals(Phase.QUESTION, session.phase());
        assertEquals(SHOVELS, shown());
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    // --- Refusals ------------------------------------------------------------------------------------

    @Test
    public void aLockedConceptIsRefusedAndTheServersProgressIsShownInstead() {
        open(false);
        choose(true);
        session.submit();
        // Meanwhile the same student, on another computer, answered this very question.
        server.submit(ALEX, SHOVELS, server.correctOption(SHOVELS), "from-another-computer-1", false, Optional.empty());
        api.next().fail(http(409, "Concept " + FIRST + " is locked until the earlier concepts are completed"));
        owner.drain();
        assertEquals("The refusal is definite, so the attempt is dropped", Optional.empty(), store.load(ALEX));
        assertEquals(Phase.LOADING, session.phase());
        settle();

        assertEquals(Phase.QUESTION, session.phase());
        assertTrue(session.notice().orElseThrow().contains("is locked until the earlier concepts are completed"));
        assertEquals(List.of("1/2", "0/2"), bars());
        assertEquals(BOOKS, shown());
        assertFalse(session.answerLocked());
        assertEquals(Optional.empty(), session.selectedOptionId());
        assertTrue("A refusal by a reachable server is not a connection problem", reportedFailures.stream().allMatch(BackendException::backendReachable));
    }

    @Test
    public void anAssignmentWithdrawnMidwayIsRefusedByTheServer() {
        open(false);
        choose(true);
        server.assignmentAvailable = false;
        session.submit();
        settle();
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.message().orElseThrow().contains("not available on the server"));
        assertEquals(0, server.attempts(ALEX));
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    @Test
    public void contentThatChangedSinceTheQuestionWasLoadedIsNotAnswered() {
        open(false);
        assertFalse(session.contentStale());
        server.revision = "f".repeat(64);
        choose(true);
        session.submit();
        settle();
        assertEquals(Phase.QUESTION, session.phase());
        assertTrue(session.notice().orElseThrow().contains("content changed"));
        // This session cannot fetch questions, so it says that whoever opened it must load the assignment again.
        assertTrue(session.contentStale());
        assertTrue(session.notice().orElseThrow().contains("exit and open the assignment again"));
        assertEquals(0, server.attempts(ALEX));
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    @Test
    public void anAccountDisabledMidwayStopsTheAssignment() {
        open(false);
        choose(true);
        session.submit();
        api.next().fail(http(403, "This account is disabled"));
        owner.drain();
        assertEquals(Phase.FAILED, session.phase());
        assertFalse(session.canRetry());
        assertTrue(session.message().orElseThrow().contains("This account is disabled"));
        assertEquals(Optional.empty(), store.load(ALEX));
    }

    // --- Recharge ------------------------------------------------------------------------------------

    @Test
    public void rechargeIsOnlyOfferedWhenTheServerReportsTheAssignmentCompleted() {
        open(true);
        assertEquals(Phase.FAILED, session.phase());
        assertTrue(session.message().orElseThrow().contains("Recharge Practice unlocks when you complete"));
        assertFalse(session.canRetry());
        assertTrue(api.submissions().isEmpty());

        open(false);
        answerShown(true);
        open(true);
        assertEquals("One credit is not completion", Phase.FAILED, session.phase());
    }

    @Test
    public void rechargeIsGradedByTheServerAndNeverChangesXpOrMastery() {
        completeAssignment();
        RemoteProgress.Assignment official = server.progress(ALEX);
        open(true);
        assertEquals(Phase.QUESTION, session.phase());
        assertEquals(6, session.practiceTotal());
        assertEquals(0, session.practiceReviewed());

        List<String> order = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            order.add(shown());
            boolean correct = i != 1; // Miss BOOKS once.
            choose(correct);
            session.submit();
            assertTrue("Sent to the Recharge endpoint", api.calls.peek().recharge);
            settle();
            SubmissionResult result = session.result().orElseThrow();
            assertTrue(result.recharge());
            assertEquals(correct, result.correct());
            assertFalse(result.creditEarned());
            assertFalse(result.conceptCompleted());
            assertEquals(0, result.xpAwarded());
            assertFalse(result.feedback().isBlank());
            assertEquals(40, session.totalXp());
            session.continueAfterFeedback();
        }
        assertEquals("The missed question returns at the end", List.of(SHOVELS, BOOKS, LANTERNS, SETTLEMENT, PARTIAL, INVOICES, BOOKS), order);
        assertEquals(Phase.PRACTICE_DONE, session.phase());
        assertEquals(6, session.practiceReviewed());
        assertEquals(40, server.totalXp(ALEX));
        assertEquals("Official mastery is exactly as it was", official, server.progress(ALEX));
        assertEquals(official, session.progress().orElseThrow());

        session.restartPractice();
        assertEquals(Phase.QUESTION, session.phase());
        assertEquals(SHOVELS, shown());
        assertEquals(0, session.practiceReviewed());
    }

    @Test
    public void aLostRechargeReplyIsRetriedWithTheSameKeyToo() {
        completeAssignment();
        open(true);
        choose(true);
        session.submit();
        String key = api.calls.peek().key;
        api.next().lose();
        owner.drain();
        assertEquals(Trouble.OUTCOME_UNKNOWN, session.trouble());
        session.retry();
        assertEquals(key, api.calls.peek().key);
        assertTrue(api.calls.peek().recharge);
        settle();
        assertTrue(session.result().orElseThrow().replayed());
        assertEquals(40, server.totalXp(ALEX));
    }

    // --- Separation ----------------------------------------------------------------------------------

    @Test
    public void twoStudentsOnOneComputerHaveIndependentProgressAndPendingAnswers() {
        FakeServer.Tokens samTokens = new FakeServer.Tokens(SAM);
        open(false);
        answerShown(true);
        session.continueAfterFeedback();
        choose(true);
        session.submit();
        String alexKey = api.calls.peek().key;
        api.next().lose();
        owner.drain();
        session.close();

        OnlineAssignmentSession sam = newSession(false, samTokens);
        sam.open();
        settle();
        assertEquals("Sam starts from nothing and does not inherit Alex's pending answer", Phase.QUESTION, sam.phase());
        assertEquals(SHOVELS, sam.question().orElseThrow().id());
        assertEquals(0, sam.totalXp());
        assertEquals(List.of(0, 0), sam.progress().orElseThrow().concepts().stream().map(RemoteProgress.Concept::correctAnswers).toList());
        sam.select(server.wrongOption(SHOVELS));
        sam.submit();
        settle();
        assertEquals(Phase.FEEDBACK, sam.phase());
        assertNotEquals(alexKey, api.submissions().getLast().key);
        assertTrue(api.submissions().getLast().token.endsWith(SAM));

        assertEquals("Alex's unresolved answer is still his alone", alexKey, store.load(ALEX).orElseThrow().idempotencyKey());
        assertEquals(Optional.empty(), store.load(SAM));
        assertEquals(20, server.totalXp(ALEX));
        assertEquals(0, server.totalXp(SAM));
    }

    @Test
    public void onlineWorkNeverTouchesLocalPracticeOrGradesAnything() throws Exception {
        Path sources = Path.of("src/main/java/com/mineledger/backend/online");
        try (Stream<Path> files = Files.list(sources)) {
            for (Path file : files.toList()) {
                String source = Files.readString(file);
                for (String forbidden : List.of("ConceptProgressionService", "LearningSession", "MultipleChoiceGrader", "RechargePractice",
                        "com.mineledger.progress", "JournalSession", "correctOptionId", "net.minecraft", "LOGGER", "System.out")) {
                    assertFalse(file.getFileName() + " must not mention " + forbidden, source.contains(forbidden));
                }
            }
        }
        completeAssignment();
        assertFalse("Server XP is never written into the local save", Files.exists(folder.getRoot().toPath().resolve("mineledger")));
    }

    @Test
    public void closingStopsEverythingStillInFlight() {
        session = newSession(false);
        session.open();
        session.close();
        int before = changes;
        api.next().deliver();
        owner.drain();
        assertEquals(before, changes);
        assertEquals(Phase.LOADING, session.phase());
        session.open();
        settle();
        assertEquals(Phase.QUESTION, session.phase());
    }
}
