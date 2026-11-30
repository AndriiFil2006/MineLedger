package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.BackendJson;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;

/**
 * The client parses the real server's bodies. {@code shared/fixtures/api_progress} is produced by the
 * backend (backend/tests/test_progress_contract.py requires the API to keep returning exactly these), so a
 * change to a response shape fails on both sides instead of only in the running game.
 */
public class OnlineProgressJsonTest {
    private static final Path PROGRESS = Path.of("..", "shared", "fixtures", "api_progress");
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static String body(String name) { return fixture(PROGRESS, name + ".json"); }

    private static SubmissionResult result(String name) { return BackendJson.submissionResult(body(name)); }

    private static List<String> bars(RemoteProgress.Assignment assignment) {
        return assignment.concepts().stream().map(concept -> concept.correctAnswers() + "/" + concept.requiredCorrectAnswers()).toList();
    }

    // --- Real server bodies --------------------------------------------------------------------------

    @Test
    public void everyFixtureIsOneThisTestKnowsAbout() throws Exception {
        try (Stream<Path> files = Files.list(PROGRESS)) {
            assertEquals(List.of("assignment_progress_partial", "progress_completed", "progress_new", "recharge_locked",
                    "submission_completes_assignment", "submission_completes_concept", "submission_correct", "submission_incorrect",
                    "submission_invalid_option", "submission_locked", "submission_recharge", "submission_replayed", "unauthenticated"),
                    files.map(file -> file.getFileName().toString().replace(".json", "")).sorted().toList());
        }
    }

    @Test
    public void aNewStudentsProgressIsZeroOfTwoWithTheSecondConceptLocked() {
        RemoteProgress.Summary summary = BackendJson.progressSummary(body("progress_new"));
        assertEquals(0, summary.totalXp());
        RemoteProgress.Assignment assignment = summary.assignment(ASSIGNMENT).orElseThrow();
        assertEquals(RemoteProgress.Status.NOT_STARTED, assignment.status());
        assertEquals(List.of("0/2", "0/2"), bars(assignment));
        assertEquals(Optional.of(FIRST), assignment.currentConceptId());
        assertEquals(List.of(false, true), assignment.concepts().stream().map(RemoteProgress.Concept::locked).toList());
        assertFalse(assignment.completed());
        assertEquals(Optional.empty(), summary.assignment("not.an.assignment"));
    }

    @Test
    public void aCompletionStandsWhenTheCurriculumLaterAsksForMoreCorrectAnswers() {
        // The server stores completions; the counts follow the current curriculum. Refusing this would lock
        // a student who finished the concept out of the whole assignment.
        String raised = body("progress_completed").replace("\"required_correct_answers\": 2", "\"required_correct_answers\": 3");
        RemoteProgress.Assignment assignment = BackendJson.progressSummary(raised).assignment(ASSIGNMENT).orElseThrow();
        assertEquals(List.of("2/3", "2/3"), bars(assignment));
        assertTrue(assignment.completed());
        assertTrue(assignment.concept(FIRST).orElseThrow().completed());
    }

    @Test
    public void aCompletedStudentsProgressIsTwoOfTwoTwiceAndFortyXp() {
        RemoteProgress.Summary summary = BackendJson.progressSummary(body("progress_completed"));
        RemoteProgress.Assignment assignment = summary.assignment(ASSIGNMENT).orElseThrow();
        assertEquals(40, summary.totalXp());
        assertEquals(List.of("2/2", "2/2"), bars(assignment));
        assertTrue(assignment.completed());
        assertEquals(Optional.empty(), assignment.currentConceptId());
        assertEquals(40, assignment.xpEarned());
        assertEquals(List.of(SHOVELS, BOOKS), assignment.concept(FIRST).orElseThrow().creditedQuestionIds());
    }

    @Test
    public void submissionResultsCarryTheServersVerdictRewardsAndProgress() {
        SubmissionResult incorrect = result("submission_incorrect");
        assertEquals(RemoteProgress.Verdict.INCORRECT, incorrect.verdict());
        assertFalse(incorrect.creditEarned());
        assertEquals(List.of("0/2", "0/2"), bars(incorrect.assignment()));
        assertEquals(List.of(SHOVELS), incorrect.assignment().concept(FIRST).orElseThrow().attemptedQuestionIds());

        SubmissionResult correct = result("submission_correct");
        assertTrue(correct.correct());
        assertTrue(correct.creditEarned());
        assertFalse(correct.conceptCompleted());
        assertFalse(correct.replayed());
        assertFalse(correct.recharge());
        assertEquals(SHOVELS, correct.questionId());
        assertEquals(FIRST, correct.conceptId());
        assertEquals(ASSIGNMENT, correct.assignmentId());
        assertEquals(Optional.of("shovels.inventory_payable"), correct.selectedOptionId());
        assertEquals(List.of("1/2", "0/2"), bars(correct.assignment()));
        assertFalse(correct.feedback().isBlank());

        SubmissionResult replayed = result("submission_replayed");
        assertTrue(replayed.replayed());
        assertEquals("A replay reports the original reward", correct.creditEarned(), replayed.creditEarned());
        assertEquals(correct.totalXp(), replayed.totalXp());

        SubmissionResult completes = result("submission_completes_concept");
        assertTrue(completes.conceptCompleted());
        assertEquals(20, completes.xpAwarded());
        assertEquals(20, completes.totalXp());
        assertEquals(Optional.of(SECOND), completes.assignment().currentConceptId());

        SubmissionResult finished = result("submission_completes_assignment");
        assertEquals(40, finished.totalXp());
        assertTrue(finished.assignment().completed());

        SubmissionResult invalid = result("submission_invalid_option");
        assertEquals(RemoteProgress.Verdict.INVALID_OPTION, invalid.verdict());
        assertFalse(invalid.creditEarned());

        SubmissionResult recharge = result("submission_recharge");
        assertTrue(recharge.recharge());
        assertTrue(recharge.correct());
        assertFalse(recharge.creditEarned());
        assertEquals(0, recharge.xpAwarded());
        assertEquals(40, recharge.totalXp());
        assertEquals("Recharge leaves official mastery alone", List.of(SHOVELS, BOOKS),
                recharge.assignment().concept(FIRST).orElseThrow().creditedQuestionIds());
    }

    @Test
    public void refusalsCarryTheServersExplanation() {
        assertTrue(BackendJson.errorDetail(body("submission_locked")).orElseThrow().contains("is locked until the earlier concepts are completed"));
        assertTrue(BackendJson.errorDetail(body("recharge_locked")).orElseThrow().contains("Recharge Practice unlocks"));
        assertEquals(Optional.of("Not authenticated"), BackendJson.errorDetail(body("unauthenticated")));
        for (String refusal : List.of("submission_locked", "recharge_locked", "unauthenticated")) {
            assertThrows(BackendException.class, () -> BackendJson.submissionResult(body(refusal)));
        }
    }

    @Test
    public void theQuestionsTheServerSendsCarryARevisionAndNoAnswerKey() {
        var content = content();
        assertTrue(content.revision().orElseThrow().matches("[0-9a-f]{64}"));
        String questions = fixture(Path.of("..", "shared", "fixtures", "api_responses"), "questions.inventory_fundamentals.json");
        for (String forbidden : List.of("correct", "explanation", "is_correct", "feedback")) assertFalse(forbidden, questions.contains("\"" + forbidden));
        assertThrows("Questions without a revision cannot be answered safely, so they are refused", BackendException.class,
                () -> BackendJson.questions(questions.replaceFirst("\"curriculum_revision\":\"[0-9a-f]+\",", "")));
        assertThrows(BackendException.class, () -> BackendJson.questions(questions.replaceFirst("\"curriculum_revision\":\"[0-9a-f]+\"",
                "\"curriculum_revision\":\"not hex; DROP\"")));
    }

    // --- Bodies that must be refused -----------------------------------------------------------------

    @Test
    public void aResultWhoseRewardsContradictItsVerdictIsRefused() {
        String correct = body("submission_correct");
        String completes = body("submission_completes_concept");
        String recharge = body("submission_recharge");
        List<String> contradictions = List.of(
                correct.replace("\"status\": \"correct\"", "\"status\": \"incorrect\""),
                correct.replace("\"correct\": true", "\"correct\": false"),
                correct.replace("\"xp_awarded\": 0", "\"xp_awarded\": 20"),
                correct.replace("\"concept_completed\": false", "\"concept_completed\": true").replace("\"credit_earned\": true", "\"credit_earned\": false"),
                completes.replace("\"credit_earned\": true", "\"credit_earned\": false"),
                recharge.replace("\"credit_earned\": false", "\"credit_earned\": true"),
                recharge.replace("\"xp_awarded\": 0", "\"xp_awarded\": 20"),
                correct.replace("\"status\": \"correct\"", "\"status\": \"mostly\""),
                correct.replace("\"mode\": \"graded\"", "\"mode\": \"bonus\""),
                correct.replace("\"xp_awarded\": 0", "\"xp_awarded\": -5"),
                correct.replace("\"total_xp\": 0", "\"total_xp\": \"lots\""),
                correct.replace("\"replayed\": false", "\"replayed\": \"no\""));
        for (String body : contradictions) {
            assertNotEquals("The edit must have changed something", correct.equals(body) || completes.equals(body) || recharge.equals(body), true);
            BackendException failure = assertThrows(body.substring(0, 60), BackendException.class, () -> BackendJson.submissionResult(body));
            assertEquals(BackendException.Kind.MALFORMED_RESPONSE, failure.kind());
        }
    }

    @Test
    public void progressThatDoesNotAddUpIsRefused() {
        String progress = body("progress_completed");
        for (String body : List.of(
                progress.replaceFirst("\"correct_answers\": 2", "\"correct_answers\": 1"),
                progress.replaceFirst("\"completed\": true", "\"completed\": false"),
                progress.replaceFirst("\"completed_concepts\": 2", "\"completed_concepts\": 1"),
                progress.replaceFirst("\"total_concepts\": 2", "\"total_concepts\": 3"),
                progress.replaceFirst("\"status\": \"completed\"", "\"status\": \"done\""),
                progress.replaceFirst("\"current_concept_id\": null", "\"current_concept_id\": \"no.such.concept\""),
                progress.replaceFirst("\"total_xp\": 40", "\"total_xp\": -1"),
                progress.replaceFirst("\"required_correct_answers\": 2", "\"required_correct_answers\": 0"),
                "{}", "[]", "", "null", "{\"total_xp\": 5}", "{\"total_xp\": 5, \"assignments\": {}}")) {
            assertNotEquals(progress, body);
            assertThrows(body.length() > 60 ? body.substring(0, 60) : body, BackendException.class, () -> BackendJson.progressSummary(body));
        }
        for (String missing : List.of("status", "feedback", "credit_earned", "xp_awarded", "total_xp", "assignment", "attempt_id", "replayed")) {
            String body = body("submission_correct").replaceFirst("\"" + missing + "\":", "\"renamed_" + missing + "\":");
            assertThrows(missing, BackendException.class, () -> BackendJson.submissionResult(body));
        }
    }

    // --- The pending-answer file ---------------------------------------------------------------------

    @Test
    public void aPendingAnswerRoundTripsPerUserAndIsRemovedWhenSettled() throws Exception {
        Path game = folder.getRoot().toPath();
        PendingSubmission.Store store = PendingSubmission.Store.files(game);
        assertEquals(Optional.empty(), store.load(ALEX));
        PendingSubmission alex = PendingSubmission.create(ALEX, ASSIGNMENT, SHOVELS, "shovels.cash", false, Optional.of("ab12"));
        PendingSubmission sam = PendingSubmission.create(SAM, ASSIGNMENT, BOOKS, "books.gross", true, Optional.empty());
        store.save(alex);
        store.save(sam);
        assertNotEquals(alex.idempotencyKey(), sam.idempotencyKey());
        assertTrue(alex.idempotencyKey().matches("[0-9a-f-]{36}"));

        PendingSubmission.Store afterRestart = PendingSubmission.Store.files(game);
        assertEquals(Optional.of(alex), afterRestart.load(ALEX));
        assertEquals(Optional.of(sam), afterRestart.load(SAM));
        Path directory = game.resolve("mineledger").resolve("pending");
        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(List.of(SAM + ".json", ALEX + ".json").stream().sorted().toList(),
                    files.map(file -> file.getFileName().toString()).sorted().toList());
        }

        afterRestart.clear(ALEX);
        assertEquals(Optional.empty(), store.load(ALEX));
        assertEquals("Clearing one student's answer leaves the other's", Optional.of(sam), store.load(SAM));
        afterRestart.clear(ALEX);
    }

    @Test
    public void anUnreadableOrForeignPendingFileIsIgnoredAndBadIdsNeverBecomeFileNames() throws Exception {
        Path game = folder.getRoot().toPath();
        PendingSubmission.Store store = PendingSubmission.Store.files(game);
        Path file = game.resolve("mineledger").resolve("pending").resolve(ALEX + ".json");
        Files.createDirectories(file.getParent());
        String valid = "{\"version\":1,\"user_id\":\"" + ALEX + "\",\"assignment_id\":\"a\",\"question_id\":\"q\",\"option_id\":\"o\","
                + "\"recharge\":false,\"idempotency_key\":\"0123456789abcdef\"}";
        Files.writeString(file, valid, StandardCharsets.UTF_8);
        assertTrue(store.load(ALEX).isPresent());
        for (String content : List.of("", "not json", "[]", "{}", valid.replace("\"version\":1", "\"version\":2"), valid.replace(ALEX, SAM),
                valid.replace("0123456789abcdef", "short"), valid.replace("\"question_id\":\"q\",", ""), valid.replace("\"o\"", "\" \""))) {
            Files.writeString(file, content, StandardCharsets.UTF_8);
            assertEquals(content, Optional.empty(), store.load(ALEX));
        }
        for (String id : new String[] {"../../evil", "alex", "", null, ALEX + "/../x"}) {
            assertEquals(Optional.empty(), store.load(id));
            store.clear(id);
        }
        assertThrows(IllegalArgumentException.class, () -> new PendingSubmission(ALEX, "a", "q", "o", false, "key with spaces!!!!!", Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new PendingSubmission(ALEX, "a", "q", " ", false, "0123456789abcdef", Optional.empty()));
        assertThrows(java.io.IOException.class, () -> store.save(new PendingSubmission("../evil", "a", "q", "o", false, "0123456789abcdef", Optional.empty())));
        assertFalse(Files.exists(game.resolve("evil.json")));
    }
}
