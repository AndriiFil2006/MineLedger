package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.CurriculumApi;
import com.mineledger.backend.RemoteCurriculum.*;
import com.mineledger.backend.online.ServerProgressView.State;

/** The Progress tab's official block: the signed-in student's server progress, and never anyone else's. */
public class ServerProgressViewTest {
    private final FakeServer.Rules server = new FakeServer.Rules();
    private final FakeServer.Api api = new FakeServer.Api(server);
    private final FakeServer.Tokens tokens = new FakeServer.Tokens(ALEX);
    private final FakeServer.OwnerThread owner = new FakeServer.OwnerThread();
    private final List<String> assignmentsRequested = new ArrayList<>();
    private BackendException curriculumFailure;
    private int changes;

    private final CurriculumApi curriculum = new CurriculumApi() {
        @Override public CompletableFuture<AssignmentDetail> assignment(String id) {
            assignmentsRequested.add(id);
            return curriculumFailure != null ? CompletableFuture.failedFuture(curriculumFailure)
                    : CompletableFuture.completedFuture(content().assignment());
        }
        @Override public CompletableFuture<Health> health() { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<Meta> meta() { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<List<CourseSummary>> courses() { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<CourseDetail> course(String id) { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<UnitDetail> unit(String id) { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<ConceptDetail> concept(String id) { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<AssignmentQuestions> assignmentQuestions(String id) { throw new UnsupportedOperationException(); }
    };

    private final ServerProgressView view = new ServerProgressView(() -> api, () -> curriculum, tokens, owner);

    private void settle() {
        owner.drain();
        while (!api.calls.isEmpty()) {
            api.next().deliver();
            owner.drain();
        }
    }

    @Test
    public void itShowsTheServersXpAndMasteryWithTheServersTitles() {
        view.addListener(() -> changes++);
        server.submit(ALEX, SHOVELS, server.correctOption(SHOVELS), "progress-view-key-0001", false, Optional.empty());
        server.submit(ALEX, BOOKS, server.correctOption(BOOKS), "progress-view-key-0002", false, Optional.empty());
        assertEquals(State.EMPTY, view.state());
        view.refresh();
        assertEquals(State.LOADING, view.state());
        settle();

        assertEquals(State.LOADED, view.state());
        assertEquals(20, view.totalXp());
        ServerProgressView.Entry entry = view.entries().getFirst();
        assertEquals("Assignment 2.1: Journal Entries", entry.assignment().title());
        assertEquals(1, entry.progress().completedConcepts());
        assertEquals(2, entry.progress().concept(FIRST).orElseThrow().correctAnswers());
        assertEquals(List.of(ASSIGNMENT), assignmentsRequested);
        assertEquals(1, changes);
        assertEquals(tokens.current(), api.history.getFirst().token);
    }

    @Test
    public void anotherStudentNeverSeesTheLastStudentsProgress() {
        server.submit(ALEX, SHOVELS, server.correctOption(SHOVELS), "progress-view-key-0001", false, Optional.empty());
        server.submit(ALEX, BOOKS, server.correctOption(BOOKS), "progress-view-key-0002", false, Optional.empty());
        view.refresh();
        settle();
        assertEquals(20, view.totalXp());

        tokens.userId = SAM;
        view.refresh();
        assertEquals("Cleared at once, before Sam's own progress arrives", State.LOADING, view.state());
        assertEquals(0, view.totalXp());
        assertTrue(view.entries().isEmpty());
        settle();
        assertEquals(0, view.totalXp());
        assertEquals(0, view.entries().getFirst().progress().completedConcepts());

        tokens.userId = null;
        view.refresh();
        assertEquals(State.EMPTY, view.state());
        assertTrue(view.entries().isEmpty());
    }

    @Test
    public void aStaleAnswerAfterClearingIsDropped() {
        view.addListener(() -> changes++);
        view.refresh();
        view.clear();
        settle();
        assertEquals(State.EMPTY, view.state());
        assertEquals(0, changes);
    }

    @Test
    public void failuresAreExplainedAndNothingIsShown() {
        view.refresh();
        api.next().fail(http(403, "You do not have permission to use this resource"));
        owner.drain();
        assertEquals(State.FAILED, view.state());
        assertTrue(view.problem().orElseThrow().contains("does not keep student progress for this account"));

        view.refresh();
        api.next().drop();
        owner.drain();
        assertEquals(State.FAILED, view.state());
        assertTrue(view.problem().orElseThrow().contains("Cannot reach the backend"));

        curriculumFailure = BackendException.malformed("the assignment is not valid JSON");
        view.refresh();
        settle();
        assertEquals(State.FAILED, view.state());
        assertTrue(view.entries().isEmpty());
        assertEquals(0, view.totalXp());
    }

    @Test
    public void anExpiredTokenIsRenewedOnce() {
        api.rejectedTokens.add(tokens.current());
        view.refresh();
        settle();
        assertEquals(State.LOADED, view.state());
        assertEquals(1, tokens.renewals);
    }
}
