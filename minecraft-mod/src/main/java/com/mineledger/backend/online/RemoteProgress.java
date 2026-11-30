package com.mineledger.backend.online;

import java.util.List;
import java.util.Optional;

/**
 * Typed views of the backend's authenticated progress and submission responses.
 *
 * <p>Everything here was decided by the server: the verdict, the credits, completion and XP. The client
 * displays these values and never computes its own. They are deliberately not the local
 * {@code ConceptProgress}/{@code AssignmentProgress} models, so server progress cannot be handed to the
 * local mastery service or written to the local save file.
 */
public final class RemoteProgress {
    public enum Verdict { CORRECT, INCORRECT, INVALID_OPTION }

    public enum Status { NOT_STARTED, IN_PROGRESS, COMPLETED }

    /** One concept's official mastery, for example 1 of 2. */
    public record Concept(String conceptId, int correctAnswers, int requiredCorrectAnswers, boolean completed, boolean locked,
            int xpAwarded, List<String> creditedQuestionIds, List<String> attemptedQuestionIds) {
        public Concept {
            creditedQuestionIds = List.copyOf(creditedQuestionIds);
            attemptedQuestionIds = List.copyOf(attemptedQuestionIds);
        }
    }

    public record Assignment(String assignmentId, Status status, int completedConcepts, int totalConcepts, int xpEarned,
            Optional<String> currentConceptId, List<Concept> concepts) {
        public Assignment { concepts = List.copyOf(concepts); }

        public boolean completed() { return status == Status.COMPLETED; }

        public Optional<Concept> concept(String conceptId) {
            return concepts.stream().filter(concept -> concept.conceptId().equals(conceptId)).findFirst();
        }
    }

    /** The student's total official XP and their progress in every available assignment. */
    public record Summary(int totalXp, List<Assignment> assignments) {
        public Summary { assignments = List.copyOf(assignments); }

        public Optional<Assignment> assignment(String assignmentId) {
            return assignments.stream().filter(assignment -> assignment.assignmentId().equals(assignmentId)).findFirst();
        }
    }

    /** The server's answer to one submission: its verdict, what it earned, and the progress that results. */
    public record SubmissionResult(String attemptId, boolean recharge, String questionId, String conceptId, String assignmentId,
            Optional<String> selectedOptionId, Verdict verdict, String feedback, boolean creditEarned, boolean conceptCompleted,
            int xpAwarded, boolean replayed, int totalXp, Assignment assignment) {
        public boolean correct() { return verdict == Verdict.CORRECT; }
    }

    private RemoteProgress() { }
}
