package com.mineledger.backend.online;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import com.mineledger.accounting.mastery.AccountingConcept;
import com.mineledger.accounting.mastery.Assignment;
import com.mineledger.accounting.mastery.MultipleChoiceQuestion;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.BackendException.Kind;
import com.mineledger.backend.BackendJson;
import com.mineledger.backend.RemoteCurriculumBrowser.AssignmentPreview;
import com.mineledger.backend.auth.AuthException;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;
import com.mineledger.education.Accounting101;

/**
 * Test doubles for online assignments.
 *
 * <p>{@link Rules} is a small in-memory stand-in for the real server's rules (PROGRESS.md): one credit per
 * distinct correct question, completion at the required count for 20 XP once, concepts in order, Recharge
 * only after completion and never rewarded, and one attempt per idempotency key. It is test code, and the
 * only thing in these tests that knows an answer key. {@link Api} delivers its answers only when a test
 * says so, and can lose a reply after the server has already recorded the answer.
 */
final class FakeServer {
    static final String ASSIGNMENT = "inventory_fundamentals";
    static final String FIRST = "inventory.purchases_on_credit";
    static final String SECOND = "payables.cash_payments";
    static final String SHOVELS = "inventory.shovels";
    static final String BOOKS = "inventory.books_discount";
    static final String LANTERNS = "inventory.lanterns_delivery";
    static final String SETTLEMENT = "payables.shovels_settlement";
    static final String PARTIAL = "payables.books_partial";
    static final String INVOICES = "payables.two_invoices";
    static final String ALEX = "6f1d2c3b-4a59-4e7f-8a1b-2c3d4e5f6a7b";
    static final String SAM = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";
    private static final Path RESPONSES = Path.of("..", "shared", "fixtures", "api_responses");

    static String fixture(Path directory, String file) {
        try {
            return Files.readString(directory.resolve(file), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** Assignment 2.1 exactly as the real backend serves it (the shared contract fixtures): no answer keys. */
    static AssignmentPreview content() {
        return AssignmentPreview.assemble(ASSIGNMENT, BackendJson.assignment(fixture(RESPONSES, "assignment.inventory_fundamentals.json")),
                List.of(BackendJson.concept(fixture(RESPONSES, "concept.inventory.purchases_on_credit.json")),
                        BackendJson.concept(fixture(RESPONSES, "concept.payables.cash_payments.json"))),
                BackendJson.questions(fixture(RESPONSES, "questions.inventory_fundamentals.json")));
    }

    static BackendException http(int status, String detail) {
        return new BackendException(Kind.HTTP_STATUS, status, "The backend answered HTTP " + status + ": " + detail, null, detail);
    }

    static BackendException timeout() { return BackendException.from(new java.util.concurrent.TimeoutException()); }

    static BackendException unreachable() { return BackendException.from(new java.net.ConnectException("refused")); }

    /** The server's rules and state for any number of students. */
    static final class Rules {
        private record Attempt(String questionId, String optionId, boolean recharge, boolean correct, boolean credit, boolean completed, int xp) { }

        private final Assignment assignment = Accounting101.CATALOG.assignment(ASSIGNMENT).orElseThrow();
        private final Map<String, Map<String, Attempt>> attemptsByUser = new HashMap<>();
        private final Map<String, Set<String>> credits = new HashMap<>();
        private final Map<String, Set<String>> attempted = new HashMap<>();
        private final Map<String, Set<String>> completions = new HashMap<>();
        boolean assignmentAvailable = true;
        String revision = content().revision().orElseThrow();

        String correctOption(String questionId) { return question(questionId).correctOptionId(); }

        String wrongOption(String questionId) {
            return question(questionId).options().stream().map(option -> option.id())
                    .filter(id -> !id.equals(correctOption(questionId))).findFirst().orElseThrow();
        }

        int attempts(String user) { return attemptsByUser.getOrDefault(user, Map.of()).size(); }
        int totalXp(String user) { return completions.getOrDefault(user, Set.of()).size() * 20; }

        private MultipleChoiceQuestion question(String questionId) {
            return assignment.concepts().stream().flatMap(concept -> concept.questions().stream())
                    .filter(item -> item.id().equals(questionId)).findFirst().orElseThrow(() -> http(404, "Question not found: " + questionId));
        }

        RemoteProgress.Assignment progress(String user) {
            Set<String> done = completions.getOrDefault(user, Set.of());
            List<RemoteProgress.Concept> concepts = new ArrayList<>();
            boolean unlocked = true;
            for (AccountingConcept concept : assignment.concepts()) {
                List<String> ids = concept.questions().stream().map(MultipleChoiceQuestion::id).toList();
                List<String> credited = ids.stream().filter(credits.getOrDefault(user, Set.of())::contains).toList();
                boolean completed = done.contains(concept.id());
                concepts.add(new RemoteProgress.Concept(concept.id(), credited.size(), concept.requiredCorrectAnswers(), completed,
                        !completed && !unlocked, completed ? 20 : 0, credited,
                        ids.stream().filter(attempted.getOrDefault(user, Set.of())::contains).toList()));
                unlocked = unlocked && completed;
            }
            int completedCount = (int) concepts.stream().filter(RemoteProgress.Concept::completed).count();
            boolean started = completedCount > 0 || concepts.stream().anyMatch(concept -> !concept.attemptedQuestionIds().isEmpty());
            return new RemoteProgress.Assignment(ASSIGNMENT, completedCount == concepts.size() ? RemoteProgress.Status.COMPLETED
                    : started ? RemoteProgress.Status.IN_PROGRESS : RemoteProgress.Status.NOT_STARTED, completedCount, concepts.size(),
                    completedCount * 20, concepts.stream().filter(concept -> !concept.completed()).map(RemoteProgress.Concept::conceptId).findFirst(),
                    concepts);
        }

        RemoteProgress.Summary summary(String user) {
            return new RemoteProgress.Summary(totalXp(user), assignmentAvailable ? List.of(progress(user)) : List.of());
        }

        SubmissionResult submit(String user, String questionId, String optionId, String key, boolean recharge, Optional<String> sentRevision) {
            Map<String, Attempt> attempts = attemptsByUser.computeIfAbsent(user, id -> new HashMap<>());
            Attempt earlier = attempts.get(key);
            if (earlier != null) {
                if (!earlier.questionId().equals(questionId) || !earlier.optionId().equals(optionId) || earlier.recharge() != recharge) {
                    throw http(422, "This idempotency key was already used for a different submission");
                }
                return result(user, earlier, true);
            }
            if (sentRevision.isPresent() && !sentRevision.get().equals(revision)) {
                throw http(409, "The course content changed after this question was loaded. Reload the assignment.");
            }
            MultipleChoiceQuestion question = question(questionId);
            if (!assignmentAvailable) throw http(409, "Assignment " + ASSIGNMENT + " is not available yet");
            RemoteProgress.Assignment before = progress(user);
            RemoteProgress.Concept concept = before.concept(question.conceptId()).orElseThrow();
            if (recharge && !before.completed()) throw http(409, "Recharge Practice unlocks when assignment " + ASSIGNMENT + " is completed");
            if (!recharge && concept.locked()) throw http(409, "Concept " + concept.conceptId() + " is locked until the earlier concepts are completed");
            boolean correct = optionId.equals(question.correctOptionId());
            boolean credit = !recharge && correct && !concept.completed() && !concept.creditedQuestionIds().contains(questionId);
            boolean completed = credit && concept.correctAnswers() + 1 >= concept.requiredCorrectAnswers();
            if (!recharge) attempted.computeIfAbsent(user, id -> new LinkedHashSet<>()).add(questionId);
            if (credit) credits.computeIfAbsent(user, id -> new LinkedHashSet<>()).add(questionId);
            if (completed) completions.computeIfAbsent(user, id -> new LinkedHashSet<>()).add(concept.conceptId());
            Attempt attempt = new Attempt(questionId, optionId, recharge, correct, credit, completed, completed ? 20 : 0);
            attempts.put(key, attempt);
            return result(user, attempt, false);
        }

        private SubmissionResult result(String user, Attempt attempt, boolean replayed) {
            MultipleChoiceQuestion question = question(attempt.questionId());
            return new SubmissionResult("attempt", attempt.recharge(), question.id(), question.conceptId(), ASSIGNMENT,
                    Optional.of(attempt.optionId()), attempt.correct() ? RemoteProgress.Verdict.CORRECT : RemoteProgress.Verdict.INCORRECT,
                    question.explanation(), attempt.credit(), attempt.completed(), attempt.xp(), replayed, totalXp(user), progress(user));
        }
    }

    /** One request the client made, waiting for the test to decide what happens to it. */
    static final class Call<T> {
        final String token;
        final String kind;
        final String questionId;
        final String optionId;
        final String key;
        final boolean recharge;
        final Optional<String> revision;
        private final java.util.function.Supplier<T> process;
        private final CompletableFuture<T> future = new CompletableFuture<>();

        Call(String token, String kind, String questionId, String optionId, String key, boolean recharge, Optional<String> revision,
                java.util.function.Supplier<T> process) {
            this.token = token;
            this.kind = kind;
            this.questionId = questionId;
            this.optionId = optionId;
            this.key = key;
            this.recharge = recharge;
            this.revision = revision;
            this.process = process;
        }

        /** The server handles the request and the reply arrives. A refusal by the server's rules arrives as its error. */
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
                // The server's answer, whatever it was, is lost with the reply.
            }
            future.completeExceptionally(timeout());
        }

        /** The request never reaches the server. */
        void drop() { future.completeExceptionally(unreachable()); }

        void fail(Throwable failure) { future.completeExceptionally(failure); }
        void answer(T value) { future.complete(value); }
    }

    /** Tokens are "token-N:<user id>"; a token in {@link #rejectedTokens} gets 401, as an expired one would. */
    static final class Api implements ProgressApi {
        final Rules rules;
        final ArrayDeque<Call<?>> calls = new ArrayDeque<>();
        final List<Call<?>> history = new ArrayList<>();
        final Set<String> rejectedTokens = new LinkedHashSet<>();

        Api(Rules rules) { this.rules = rules; }

        private String user(String token) {
            if (rejectedTokens.contains(token)) throw http(401, "Not authenticated");
            return token.substring(token.indexOf(':') + 1);
        }

        @Override public CompletableFuture<RemoteProgress.Summary> progress(String token) {
            Call<RemoteProgress.Summary> call = new Call<>(token, "progress", null, null, null, false, Optional.empty(),
                    () -> rules.summary(user(token)));
            calls.add(call);
            history.add(call);
            return call.future;
        }

        @Override public CompletableFuture<SubmissionResult> submit(String token, String questionId, String optionId, String key,
                boolean recharge, Optional<String> revision) {
            Call<SubmissionResult> call = new Call<>(token, "submit", questionId, optionId, key, recharge, revision,
                    () -> rules.submit(user(token), questionId, optionId, key, recharge, revision));
            calls.add(call);
            history.add(call);
            return call.future;
        }

        @SuppressWarnings("unchecked") <T> Call<T> next() { return (Call<T>) calls.remove(); }
        List<Call<?>> submissions() { return history.stream().filter(call -> call.kind.equals("submit")).toList(); }
    }

    /** The signed-in account. {@code renew()} issues a new token, as a refresh would. */
    static final class Tokens implements TokenSource {
        String userId;
        int issued = 1;
        int renewals;
        boolean renewalFails;
        /** The sign-in service cannot be reached: nothing is known about the account, which stays signed in. */
        boolean providerUnreachable;

        Tokens(String userId) { this.userId = userId; }

        String current() { return "token-" + issued + ":" + userId; }

        @Override public Optional<String> userId() { return Optional.ofNullable(userId); }
        @Override public CompletableFuture<String> accessToken() {
            return userId == null ? CompletableFuture.failedFuture(new AuthException(AuthException.Kind.REJECTED, "You are not signed in."))
                    : CompletableFuture.completedFuture(current());
        }
        @Override public CompletableFuture<String> renewedAccessToken() {
            renewals++;
            if (providerUnreachable) {
                return CompletableFuture.failedFuture(new AuthException(AuthException.Kind.NETWORK, "The sign-in service could not be reached."));
            }
            if (renewalFails || userId == null) {
                userId = null;
                return CompletableFuture.failedFuture(new AuthException(AuthException.Kind.REJECTED, "Your sign-in has expired. Please sign in again."));
            }
            issued++;
            return CompletableFuture.completedFuture(current());
        }
    }

    /** Stands in for Minecraft's client thread: nothing runs until the test drains it. */
    static final class OwnerThread implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(Runnable task) { tasks.add(task); }
        boolean drain() {
            boolean any = !tasks.isEmpty();
            while (!tasks.isEmpty()) tasks.poll().run();
            return any;
        }
    }

    private FakeServer() { }
}
