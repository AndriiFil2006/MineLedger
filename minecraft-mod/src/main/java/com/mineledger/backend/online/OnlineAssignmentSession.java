package com.mineledger.backend.online;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.RemoteCurriculum.ConceptDetail;
import com.mineledger.backend.RemoteCurriculum.Question;
import com.mineledger.backend.RemoteCurriculumBrowser.AssignmentPreview;
import com.mineledger.backend.auth.AuthException;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;

/**
 * One signed-in student working through one assignment on the server, officially or as Recharge Practice.
 *
 * <p><b>The server is the authority.</b> This class sends a question ID, an option ID and an idempotency
 * key, and displays what comes back. It never grades, never counts credits, never decides completion and
 * never computes XP; it has no access to the local mastery service or the local save file. The only
 * choice it makes is which eligible question to show next, from the progress the server reported.
 *
 * <p><b>An answer is never sent twice as two attempts.</b> Submitting creates a {@link PendingSubmission}
 * with a fresh key and saves it before anything is sent. Until the server gives a definite answer, the
 * selection is locked, nothing new can be submitted, and every resend uses that same key, so the server
 * returns the original result rather than recording or rewarding again. A timeout or dropped connection
 * is "outcome unknown", never an assumed failure. The pending attempt outlives the screen and the game,
 * and is reconciled first the next time an assignment is opened.
 *
 * <p>Threading: call every method on the owner thread (Minecraft's client thread). Requests run elsewhere
 * and results are handed to {@code ownerThread} before any state changes. Each request carries a ticket;
 * a result whose ticket is no longer current, or that arrives while the session is closed, is discarded.
 */
public final class OnlineAssignmentSession {
    public enum Phase {
        /** Fetching the student's progress, before anything can be answered. */
        LOADING,
        /** Nothing can be shown; see {@link #message()} and {@link #canRetry()}. */
        FAILED,
        /** A question is shown and an answer may be chosen. */
        QUESTION,
        /** The chosen answer has been sent and no answer has come back yet. The selection is locked. */
        SUBMITTING,
        /** The server's verdict and explanation are shown. */
        FEEDBACK,
        /** The answer was sent (or could not be) and its outcome is not known. Only Retry is offered. */
        UNRESOLVED,
        /** Every concept is completed (official mode). */
        COMPLETED,
        /** Every question was reviewed correctly (Recharge mode). */
        PRACTICE_DONE
    }

    /** Why an answer is {@link Phase#UNRESOLVED}. */
    public enum Trouble {
        NONE,
        /** The request may or may not have reached the server. */
        OUTCOME_UNKNOWN,
        /** The request was not accepted because the sign-in is no longer valid. */
        SIGN_IN_NEEDED
    }

    static final String OUTCOME_UNKNOWN = "The server did not confirm your answer, so it may or may not have been recorded. "
            + "Your answer is saved. Press Retry to check: it cannot be counted twice.";
    /** Says nothing about whether it was recorded: an earlier send of the same answer may have reached the server. */
    static final String SIGN_IN_NEEDED = "Your sign-in is no longer accepted, so the server could not check your answer. "
            + "Your answer is saved. Sign in again in MineLedger Settings, then come back and press Retry: it cannot be counted twice.";

    private final AssignmentPreview content;
    private final boolean recharge;
    private final Supplier<? extends ProgressApi> api;
    private final TokenSource tokens;
    private final PendingSubmission.Store store;
    private final Executor ownerThread;
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private Consumer<BackendException> failureListener = failure -> { };

    private boolean open;
    private long ticket;
    private Phase phase = Phase.LOADING;
    private boolean loaded;
    private boolean canRetry;
    private boolean contentStale;
    private Trouble trouble = Trouble.NONE;
    private String message;
    private String notice;
    private RemoteProgress.Assignment progress;
    private int totalXp;
    private Question question;
    private String selectedOptionId;
    private SubmissionResult result;
    private PendingSubmission pending;
    private String lastAttemptedQuestionId;
    private Deque<Question> practiceQueue;
    private int practiceTotal;

    /**
     * @param content  the assignment exactly as the server described it when it was opened: titles,
     *                 questions without answer keys, and the revision they came from
     * @param recharge true for Recharge Practice, which the server grades but never rewards
     */
    public OnlineAssignmentSession(AssignmentPreview content, boolean recharge, Supplier<? extends ProgressApi> api,
            TokenSource tokens, PendingSubmission.Store store, Executor ownerThread) {
        this.content = content;
        this.recharge = recharge;
        this.api = api;
        this.tokens = tokens;
        this.store = store;
        this.ownerThread = ownerThread;
    }

    public AssignmentPreview content() { return content; }
    public boolean recharge() { return recharge; }
    public Phase phase() { return phase; }
    public Trouble trouble() { return trouble; }
    /** What went wrong, for {@link Phase#FAILED} and {@link Phase#UNRESOLVED}. */
    public Optional<String> message() { return Optional.ofNullable(message); }
    /** Something the student should know that does not stop them, such as a refused answer. */
    public Optional<String> notice() { return Optional.ofNullable(notice); }
    public boolean canRetry() { return canRetry; }
    /**
     * True once the server has shown that {@link #content()} may no longer match what it holds. This session
     * cannot fetch content, so whoever opened it must load the assignment again before starting another.
     */
    public boolean contentStale() { return contentStale; }
    /** The server's progress for this assignment; absent until the first load succeeds. */
    public Optional<RemoteProgress.Assignment> progress() { return Optional.ofNullable(progress); }
    /** The student's total official XP as last reported by the server. */
    public int totalXp() { return totalXp; }
    public Optional<Question> question() { return Optional.ofNullable(question); }
    public Optional<String> selectedOptionId() { return Optional.ofNullable(selectedOptionId); }
    /** The server's verdict, during {@link Phase#FEEDBACK}. */
    public Optional<SubmissionResult> result() { return Optional.ofNullable(result); }
    /** True while an answer's outcome is unresolved: nothing else may be chosen or submitted. */
    public boolean answerLocked() { return pending != null; }
    public int practiceReviewed() { return practiceQueue == null ? 0 : practiceTotal - practiceQueue.size(); }
    public int practiceTotal() { return practiceTotal; }

    /** The concept the screen should present: the shown question's, otherwise the one the server says is current. */
    public Optional<ConceptDetail> displayedConcept() {
        if (question != null) return content.concept(question.conceptId());
        return progress == null ? Optional.empty() : progress.currentConceptId().flatMap(content::concept);
    }

    public void addListener(Runnable listener) { listeners.add(listener); }
    public void removeListener(Runnable listener) { listeners.remove(listener); }

    /** Told about each failed request (on the owner thread, never for stale ones) so connection state can follow. */
    public void setFailureListener(Consumer<BackendException> listener) {
        failureListener = listener == null ? failure -> { } : listener;
    }

    // --- Lifecycle -----------------------------------------------------------------------------------

    /**
     * The screen is showing this session. The first call loads progress. A later call, after
     * {@link #close()}, picks up whatever the closed screen missed: an answer that was in flight is sent
     * again with its original key.
     */
    public void open() {
        if (open) return;
        open = true;
        if (!loaded || phase == Phase.LOADING) load();
        else if (phase == Phase.SUBMITTING) send();
    }

    /** The screen went away. Answers still in flight are ignored here and reconciled on the next {@link #open()}. */
    public void close() {
        open = false;
        ticket++;
    }

    private void load() {
        long mine = ++ticket;
        phase = Phase.LOADING;
        message = null;
        canRetry = false;
        Authorized.call(tokens, ownerThread, token -> api.get().progress(token)).whenCompleteAsync((summary, failure) -> {
            if (!open || mine != ticket) return;
            if (failure != null) {
                failed(describe(failure), Authorized.status(failure) != 403);
                report(failure);
                return;
            }
            Optional<RemoteProgress.Assignment> mineOnly = summary.assignment(content.assignment().id());
            if (mineOnly.isEmpty()) {
                failed("This assignment is not available on the server right now.", true);
                return;
            }
            if (!sameConcepts(mineOnly.get())) {
                contentStale = true;
                failed("The course content on the server has changed. Go back and open the assignment again.", false);
                return;
            }
            progress = mineOnly.get();
            totalXp = summary.totalXp();
            loaded = true;
            // An earlier answer whose outcome is unknown is settled before anything new can be attempted.
            Optional<PendingSubmission> unresolved = tokens.userId().flatMap(store::load);
            if (unresolved.isPresent()) {
                pending = unresolved.get();
                showPendingQuestion();
                phase = Phase.SUBMITTING;
                send();
            } else {
                enter();
            }
            changed();
        }, ownerThread);
    }

    private boolean sameConcepts(RemoteProgress.Assignment reported) {
        return reported.concepts().stream().map(RemoteProgress.Concept::conceptId).toList()
                .equals(content.concepts().stream().map(ConceptDetail::id).toList());
    }

    /** Chooses what to show from the server's progress. Never changes progress. */
    private void enter() {
        question = null;
        selectedOptionId = null;
        result = null;
        trouble = Trouble.NONE;
        message = null;
        if (recharge) {
            if (!progress.completed()) {
                failed("Recharge Practice unlocks when you complete this assignment on the server.", false);
                return;
            }
            if (practiceQueue == null) {
                practiceQueue = new ArrayDeque<>(content.questions());
                practiceTotal = practiceQueue.size();
            }
            question = practiceQueue.peekFirst();
            phase = question == null ? Phase.PRACTICE_DONE : Phase.QUESTION;
            return;
        }
        if (progress.completed()) {
            phase = Phase.COMPLETED;
            return;
        }
        question = nextQuestion().orElse(null);
        if (question == null) failed("There are no more distinct questions for this concept. Your earned credits are kept.", false);
        else phase = Phase.QUESTION;
    }

    /**
     * The same order the offline client uses: questions not yet answered first, then missed questions in
     * rotation. Questions the server has credited are never shown again. Which questions count as credited
     * or attempted is the server's statement, not this client's.
     */
    private Optional<Question> nextQuestion() {
        Optional<RemoteProgress.Concept> current = progress.currentConceptId().flatMap(progress::concept);
        if (current.isEmpty()) return Optional.empty();
        List<Question> eligible = content.questions().stream()
                .filter(candidate -> candidate.conceptId().equals(current.get().conceptId()))
                .filter(candidate -> !current.get().creditedQuestionIds().contains(candidate.id())).toList();
        Optional<Question> unseen = eligible.stream()
                .filter(candidate -> !current.get().attemptedQuestionIds().contains(candidate.id())).findFirst();
        if (unseen.isPresent() || eligible.isEmpty()) return unseen;
        for (int i = 0; i < eligible.size(); i++) {
            if (eligible.get(i).id().equals(lastAttemptedQuestionId)) return Optional.of(eligible.get((i + 1) % eligible.size()));
        }
        return Optional.of(eligible.getFirst());
    }

    // --- Answering -----------------------------------------------------------------------------------

    /** Chooses an answer. Ignored unless a question is waiting for one. */
    public void select(String optionId) {
        if (phase != Phase.QUESTION || pending != null || question == null
                || question.options().stream().noneMatch(option -> option.id().equals(optionId))) return;
        selectedOptionId = optionId;
        changed();
    }

    /**
     * Sends the chosen answer as a new attempt with a new idempotency key. Ignored unless an answer is
     * chosen and nothing is pending, so pressing Submit twice sends one attempt.
     */
    public void submit() {
        if (phase != Phase.QUESTION || pending != null || question == null || selectedOptionId == null) return;
        Optional<String> userId = tokens.userId();
        if (userId.isEmpty()) {
            notice = "You are signed out. Sign in again in MineLedger Settings to submit answers.";
            changed();
            return;
        }
        pending = PendingSubmission.create(userId.get(), content.assignment().id(), question.id(), selectedOptionId, recharge,
                content.revision());
        notice = null;
        try {
            store.save(pending);
        } catch (IOException | RuntimeException exception) {
            notice = "This answer could not be saved on this computer. If the game closes before the server replies, "
                    + "check your progress before answering this question again.";
        }
        phase = Phase.SUBMITTING;
        send();
        changed();
    }

    /** Sends the pending attempt. Called for the first send and for every retry: the key never changes. */
    private void send() {
        long mine = ++ticket;
        PendingSubmission attempt = pending;
        Authorized.call(tokens, ownerThread, token -> api.get().submit(token, attempt.questionId(), attempt.optionId(),
                attempt.idempotencyKey(), attempt.recharge(), attempt.revision())).whenCompleteAsync((answer, failure) -> {
                    if (!open || mine != ticket) return;
                    if (failure == null && !answers(answer, attempt)) {
                        failure = BackendException.malformed("the result is for a different answer");
                    }
                    if (failure == null) resolved(answer);
                    else unresolved(failure);
                    changed();
                }, ownerThread);
    }

    private static boolean answers(SubmissionResult answer, PendingSubmission attempt) {
        return answer.questionId().equals(attempt.questionId()) && answer.recharge() == attempt.recharge()
                && answer.selectedOptionId().equals(Optional.of(attempt.optionId()));
    }

    /** The server answered definitely. Its progress replaces whatever was shown. */
    private void resolved(SubmissionResult answer) {
        PendingSubmission attempt = pending;
        store.clear(attempt.userId());
        pending = null;
        trouble = Trouble.NONE;
        message = null;
        totalXp = answer.totalXp();
        Optional<Question> answered = content.questions().stream().filter(item -> item.id().equals(answer.questionId())).findFirst();
        if (!answer.assignmentId().equals(content.assignment().id()) || answered.isEmpty() || !sameConcepts(answer.assignment())) {
            // An answer left over from another assignment: settled now, and this assignment carries on.
            enter();
            return;
        }
        progress = answer.assignment();
        question = answered.get();
        selectedOptionId = attempt.optionId();
        result = answer;
        if (!answer.recharge()) lastAttemptedQuestionId = answer.questionId();
        phase = Phase.FEEDBACK;
    }

    private void unresolved(Throwable failure) {
        Throwable cause = AuthException.unwrap(failure);
        int status = Authorized.status(cause);
        report(cause);
        if (status == 403) {
            // The account itself is refused (disabled, or not a student): nothing was recorded.
            abandonPending();
            failed(describe(cause), false);
        } else if (status == 404 || status == 409 || status == 422 || status == 400) {
            // A definite refusal: nothing was recorded. The server's progress says what to show instead.
            // The questions or their revision may be out of date, and only reopening the assignment refreshes them.
            abandonPending();
            contentStale = true;
            String reason = detail(cause);
            load();
            notice = "The server did not accept that answer: " + reason
                    + (status == 409 ? " If this happens again, exit and open the assignment again." : "");
        } else if (status == 401 || cause instanceof AuthException known && known.kind() != AuthException.Kind.NETWORK) {
            phase = Phase.UNRESOLVED;
            trouble = Trouble.SIGN_IN_NEEDED;
            message = status == 401 ? SIGN_IN_NEEDED : cause.getMessage() + " Your answer is saved; press Retry once you are signed in.";
            canRetry = true;
        } else {
            // Timeout, dropped connection, server error, unreadable reply, or a sign-in service that could not
            // be reached to renew the token: the answer may have been recorded, now or by an earlier send.
            phase = Phase.UNRESOLVED;
            trouble = Trouble.OUTCOME_UNKNOWN;
            message = OUTCOME_UNKNOWN;
            canRetry = true;
        }
    }

    private void abandonPending() {
        store.clear(pending.userId());
        pending = null;
        selectedOptionId = null;
        trouble = Trouble.NONE;
    }

    /** Shows the question a restored pending answer belongs to, with that answer selected, if it is in this assignment. */
    private void showPendingQuestion() {
        question = content.questions().stream().filter(item -> item.id().equals(pending.questionId())).findFirst().orElse(null);
        selectedOptionId = question == null ? null : pending.optionId();
        result = null;
    }

    /** After feedback: the next eligible question, the next concept, or the summary. */
    public void continueAfterFeedback() {
        if (phase != Phase.FEEDBACK) return;
        if (recharge && result.recharge() && practiceQueue != null && question.equals(practiceQueue.peekFirst())) {
            Question reviewed = practiceQueue.removeFirst();
            if (!result.correct()) practiceQueue.addLast(reviewed);
        }
        notice = null;
        enter();
        changed();
    }

    /** Starts Recharge again from the first question. Recharge mode only. */
    public void restartPractice() {
        if (!recharge || phase != Phase.PRACTICE_DONE) return;
        practiceQueue = null;
        enter();
        changed();
    }

    /**
     * Retry: resends an unresolved answer with its original key, or reloads after a failed load.
     * Ignored when there is nothing to retry.
     */
    public void retry() {
        if (!canRetry) return;
        canRetry = false;
        if (phase == Phase.UNRESOLVED && pending != null) {
            phase = Phase.SUBMITTING;
            message = null;
            send();
        } else if (phase == Phase.FAILED) {
            load();
        }
        changed();
    }

    // --- Internals -----------------------------------------------------------------------------------

    private void failed(String why, boolean retryable) {
        phase = Phase.FAILED;
        message = why;
        canRetry = retryable;
        changed();
    }

    private void report(Throwable failure) {
        if (AuthException.unwrap(failure) instanceof BackendException known) failureListener.accept(known);
    }

    private static String detail(Throwable failure) {
        return failure instanceof BackendException known ? known.detail().orElse(known.getMessage()) : failure.getMessage();
    }

    private static String describe(Throwable failure) {
        Throwable cause = AuthException.unwrap(failure);
        if (cause instanceof AuthException known) return known.getMessage();
        if (cause instanceof BackendException known) {
            return switch (Authorized.status(known)) {
                case 401 -> "Your sign-in is no longer accepted. Sign in again in MineLedger Settings.";
                case 403 -> "The server does not allow this account to do assignments" + known.detail().map(text -> ": " + text).orElse(".");
                case 404 -> "This MineLedger server does not support online assignments yet.";
                case 503 -> "Sign-in is not available on the MineLedger server right now.";
                default -> known.getMessage();
            };
        }
        return "The request failed unexpectedly (" + cause.getClass().getSimpleName() + ").";
    }

    private void changed() {
        for (Runnable listener : List.copyOf(listeners)) listener.run();
    }
}
