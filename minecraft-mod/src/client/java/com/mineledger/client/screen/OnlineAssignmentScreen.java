package com.mineledger.client.screen;

import java.util.List;
import com.mineledger.backend.ConnectionManager;
import com.mineledger.backend.RemoteCurriculum.ConceptDetail;
import com.mineledger.backend.RemoteCurriculumBrowser.AssignmentPreview;
import com.mineledger.backend.online.OnlineAssignmentSession;
import com.mineledger.backend.online.OnlineAssignmentSession.Phase;
import com.mineledger.backend.online.OnlineAssignmentSession.Trouble;
import com.mineledger.backend.online.RemoteProgress;
import com.mineledger.client.BackendRuntime;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.network.chat.Component;

/**
 * The assignment window for official online work and online Recharge. It is the same compact window as
 * local practice, built from the same widgets, but everything it shows comes from
 * {@link OnlineAssignmentSession}: the server's questions, verdicts, mastery and XP. Nothing here grades,
 * and the local progression service and local save file are never touched.
 */
public final class OnlineAssignmentScreen extends ScaledAppScreen {
    private final MineLedgerScreen parent;
    private final OnlineAssignmentSession session;
    private final ConnectionManager connection = BackendRuntime.connection();
    private final Runnable sessionListener = this::refresh;
    private final Runnable connectionListener = this::connectionChanged;
    private boolean building;
    /**
     * How long the window on screen is left exactly as it is while the server is asked for the next one.
     * A hosted database answers in a few tenths of a second, so a normal reply replaces the current view
     * directly, with no "loading" or "sending" view flashing in between. Only a slower reply shows one.
     */
    static final long QUIET_WAIT_MILLIS = 1000;
    private static final long SENDING_NOTICE_DELAY_MILLIS = QUIET_WAIT_MILLIS;

    /** An assignment that has been asked for and is loading behind the screen it was opened from. */
    private record Pending(OnlineAssignmentScreen screen, net.minecraft.client.gui.screens.Screen from, long since) { }
    private static Pending pending;
    private final Runnable arrival = OnlineAssignmentScreen::showPendingIfLoaded;
    /** The phase the widgets on screen were built for. */
    private Phase builtPhase = Phase.LOADING;
    private long sendingSince = -1;
    private int left;
    private int top;
    private int panelWidth;
    private int panelHeight;
    private String conceptPosition = "";

    OnlineAssignmentScreen(MineLedgerScreen parent, AssignmentPreview content, boolean recharge) {
        super(Component.literal("MineLedger"));
        this.parent = parent;
        session = new OnlineAssignmentSession(content, recharge, BackendRuntime::progressApi, BackendRuntime.tokens(),
                BackendRuntime.pendingSubmissions(), minecraft()::execute);
        session.setFailureListener(connection::reportRequestFailure);
    }

    private static net.minecraft.client.Minecraft minecraft() { return net.minecraft.client.Minecraft.getInstance(); }

    /**
     * Opens an assignment without flashing a loading window: the progress is fetched while {@code from} stays
     * on screen, and the assignment appears once it has something to show, or after {@link #QUIET_WAIT_MILLIS}
     * with its loading view if the server is slow. {@code from} must call {@link #tickPending()} each tick.
     */
    static void open(net.minecraft.client.gui.screens.Screen from, MineLedgerScreen parent, AssignmentPreview content, boolean recharge) {
        if (pending != null && pending.from() == from) return; // already opening: a second click starts nothing new
        abandonPending();
        OnlineAssignmentScreen screen = new OnlineAssignmentScreen(parent, content, recharge);
        pending = new Pending(screen, from, System.currentTimeMillis());
        screen.session.addListener(screen.arrival);
        screen.session.open();
    }

    /** Shows the assignment being opened once it is due; forgets it if the player has gone somewhere else. */
    static void tickPending() {
        if (pending == null) return;
        if (minecraft().gui.screen() != pending.from()) abandonPending();
        else if (System.currentTimeMillis() - pending.since() >= QUIET_WAIT_MILLIS) showPending();
    }

    private static void showPendingIfLoaded() {
        if (pending == null || pending.screen().session.phase() == Phase.LOADING) return;
        if (minecraft().gui.screen() == pending.from()) showPending();
        else abandonPending();
    }

    private static void showPending() {
        Pending opening = pending;
        pending = null;
        opening.screen().session.removeListener(opening.screen().arrival);
        minecraft().gui.setScreen(opening.screen());
    }

    private static void abandonPending() {
        if (pending == null) return;
        pending.screen().session.removeListener(pending.screen().arrival);
        pending.screen().session.close();
        pending = null;
    }

    /** Results arrive on the client thread; only the screen currently shown is rebuilt. */
    private void refresh() {
        if (building || minecraft().gui.screen() != this || waitingQuietly()) return;
        rebuildWidgets();
    }

    /**
     * True while an answer has just been sent and the window should stay exactly as it was. A normal reply
     * arrives well within the delay, so the window goes straight from the question to the verdict with no
     * "Sending..." in between. Nothing can be changed meanwhile: the session ignores input while sending.
     */
    private boolean waitingQuietly() {
        if (session.phase() != Phase.SUBMITTING || builtPhase == Phase.SUBMITTING || builtPhase == Phase.LOADING) return false;
        if (sendingSince < 0) sendingSince = System.currentTimeMillis();
        return System.currentTimeMillis() - sendingSince < SENDING_NOTICE_DELAY_MILLIS;
    }

    @Override
    public void tick() {
        super.tick();
        tickPending();
        // A slow reply: now say that the answer is on its way.
        if (!building && sendingSince >= 0 && session.phase() == Phase.SUBMITTING && builtPhase != Phase.SUBMITTING && !waitingQuietly()) {
            rebuildWidgets();
        }
    }

    /** Once the server is reachable again, an answer whose outcome is unknown is checked with its original key. */
    private void connectionChanged() {
        if (connection.state() == ConnectionManager.State.ONLINE && !connection.checking()
                && session.phase() == Phase.UNRESOLVED && session.trouble() == Trouble.OUTCOME_UNKNOWN) {
            session.retry();
        }
        refresh();
    }

    @Override
    public void removed() {
        session.removeListener(sessionListener);
        connection.removeListener(connectionListener);
        session.close(); // A late answer must not touch a screen that is gone; the session reconciles it on reopening.
        super.removed();
    }

    @Override
    protected void init() {
        building = true;
        try {
            session.addListener(sessionListener);
            connection.addListener(connectionListener);
            session.open();
            build();
        } finally {
            building = false;
        }
    }

    private void build() {
        builtPhase = session.phase();
        if (builtPhase != Phase.SUBMITTING) sendingSince = -1;
        panelWidth = 600;
        int innerWidth = panelWidth - 28;
        List<ConceptDetail> concepts = session.content().concepts();
        ConceptDetail concept = session.displayedConcept().orElse(null);
        int conceptNumber = concept == null ? concepts.size() : concepts.indexOf(concept) + 1;
        conceptPosition = "Concept " + conceptNumber + "/" + concepts.size();

        ConceptProgressStripWidget strip = session.progress().map(progress -> new ConceptProgressStripWidget(font, innerWidth,
                progress.completedConcepts() + " of " + progress.totalConcepts() + " concepts completed  ·  server progress",
                concepts.stream().map(item -> {
                    RemoteProgress.Concept mastery = progress.concept(item.id()).orElseThrow();
                    return new ConceptProgressStripWidget.Bar(item.title(), mastery.correctAnswers(), mastery.requiredCorrectAnswers(),
                            mastery.completed(), concept != null && item.id().equals(concept.id()));
                }).toList(), () -> viewport)).orElse(null);
        int stripHeight = strip == null ? 0 : strip.getHeight() + 6;

        LinearLayout content = body(innerWidth, concept);
        content.arrangeElements();
        panelHeight = 42 + stripHeight + 36 + content.getHeight();
        fitWindow(panelWidth, panelHeight);
        left = 0;
        top = 0;
        if (strip != null) {
            strip.setPosition(left + 14, top + 42);
            addRenderableWidget(strip);
        }
        content.setX(left + 14);
        content.setY(top + 42 + stripHeight);
        content.visitWidgets(this::addRenderableWidget);
        addRenderableWidget(Button.builder(Component.literal("Exit Assignment"), button -> onClose())
                .bounds(left + panelWidth - 110, top + 9, 96, 20).build());
        actions(concept);
    }

    private String eyebrow() { return session.recharge() ? "ONLINE RECHARGE PRACTICE" : "ONLINE  ·  MULTIPLE CHOICE"; }

    private LinearLayout body(int width, ConceptDetail concept) {
        LinearLayout body = LinearLayout.vertical().spacing(4);
        Phase phase = session.phase();
        var question = session.question().orElse(null);
        if (phase == Phase.LOADING) {
            body.addChild(new AssignmentTextPanel(font, width, eyebrow(), "Loading your progress...",
                    "Asking the MineLedger server where you left off.", AssignmentStyle.ACCENT));
        } else if (phase == Phase.FAILED) {
            body.addChild(new AssignmentTextPanel(font, width, eyebrow(), "This assignment cannot be shown right now",
                    session.message().orElse("") + "\nOffline practice is not used in its place.", AssignmentStyle.WARNING));
        } else if (phase == Phase.COMPLETED) {
            body.addChild(new AssignmentTextPanel(font, width, "SERVER PROGRESS", "Assignment Completed",
                    "All " + session.progress().orElseThrow().completedConcepts() + " concepts are mastered on the MineLedger server. This assignment earned "
                            + session.progress().orElseThrow().xpEarned() + " server XP; your total is " + session.totalXp() + " server XP.",
                    AssignmentStyle.SUCCESS));
        } else if (phase == Phase.PRACTICE_DONE) {
            body.addChild(new AssignmentTextPanel(font, width, eyebrow(), "Practice Complete",
                    "You reviewed all " + session.practiceTotal() + " questions correctly. No XP was awarded. Your official mastery is unchanged.",
                    AssignmentStyle.SUCCESS));
        } else if (question == null) {
            body.addChild(new AssignmentTextPanel(font, width, eyebrow(), status(null).heading, status(null).text, status(null).accent));
        } else {
            body.addChild(new AssignmentTextPanel(font, width, eyebrow(), concept == null ? "" : concept.title(), question.prompt(), AssignmentStyle.ACCENT));
            String selected = session.selectedOptionId().orElse(null);
            for (var option : question.options()) {
                AnswerOptionButton choice = body.addChild(new AnswerOptionButton(font, width, option.text(),
                        () -> option.id().equals(selected), () -> session.select(option.id())));
                // The answer cannot be changed once it has been sent, until the server has settled it.
                choice.active = phase == Phase.QUESTION;
            }
            Status status = status(concept);
            body.addChild(new AssignmentTextPanel(font, width, "", status.heading, status.text, status.accent));
        }
        return body;
    }

    private record Status(String heading, String text, int accent) { }

    private Status status(ConceptDetail concept) {
        String mastery = concept == null ? "" : session.progress().flatMap(progress -> progress.concept(concept.id()))
                .map(item -> item.correctAnswers() + "/" + item.requiredCorrectAnswers() + " correct").orElse("");
        String notice = session.notice().map(text -> text + "\n").orElse("");
        return switch (session.phase()) {
            // While an answer to the question on screen is being sent, the card keeps the question's own text (the
            // default below), so a slow reply changes only the button and nothing moves.
            case SUBMITTING -> session.question().isPresent() ? questionStatus(concept, mastery, notice)
                    : new Status("Checking your last answer...",
                            notice + "Waiting for the MineLedger server. Your answer is locked until it replies.", AssignmentStyle.ACCENT);
            case UNRESOLVED -> new Status(session.trouble() == Trouble.SIGN_IN_NEEDED ? "Sign-in needed" : "Outcome unknown",
                    session.message().orElse(""), AssignmentStyle.WARNING);
            case FEEDBACK -> {
                var result = session.result().orElseThrow();
                String heading;
                if (result.recharge()) {
                    heading = result.correct() ? "Correct  ·  Practice only, no XP" : "Not quite  ·  This question will return later";
                } else {
                    heading = (result.correct() ? "Correct  ·  " : "Not quite  ·  ") + mastery;
                    if (result.conceptCompleted()) heading += "  ·  Concept Completed! +" + result.xpAwarded() + " server XP";
                    else if (result.correct() && !result.creditEarned()) heading += "  ·  already credited";
                }
                yield new Status(heading, result.feedback(), result.correct() ? AssignmentStyle.SUCCESS : AssignmentStyle.WARNING);
            }
            default -> questionStatus(concept, mastery, notice);
        };
    }

    private Status questionStatus(ConceptDetail concept, String mastery, String notice) {
        return session.recharge()
                ? new Status("Practice only  ·  " + session.practiceReviewed() + "/" + session.practiceTotal() + " reviewed",
                        notice + "Graded by the MineLedger server. Missed questions return later. No XP or mastery credits are awarded.",
                        AssignmentStyle.ACCENT)
                : new Status("Your next step  ·  " + mastery,
                        notice + "Select one answer. The MineLedger server grades it and records your progress."
                                + required(concept), AssignmentStyle.ACCENT);
    }

    /** How many correct answers the server asks for, in its own number rather than the offline default. */
    private String required(ConceptDetail concept) {
        if (concept == null) return "";
        return session.progress().flatMap(progress -> progress.concept(concept.id())).map(item -> item.requiredCorrectAnswers() == 1
                ? " One correct question completes this concept."
                : " " + item.requiredCorrectAnswers() + " distinct correct questions complete this concept.").orElse("");
    }

    private void actions(ConceptDetail concept) {
        int y = top + panelHeight - 27;
        int width = Math.min(124, (panelWidth - 86) / 2);
        int right = left + panelWidth - 14;
        int second = right - width * 2 - 6;
        Phase phase = session.phase();
        if (session.question().isPresent() && concept != null) {
            Button learn = addRenderableWidget(Button.builder(Component.literal(concept.lesson().isPresent()
                    ? "Learn / Review Concept" : "Lesson Unavailable"), button -> concept.lesson().ifPresent(lesson ->
                            minecraft.gui.setScreen(new ConceptLessonScreen(this, lesson, concept.title()))))
                    .bounds(second, y, width, 20).build());
            learn.active = concept.lesson().isPresent();
        }
        switch (phase) {
            case QUESTION -> addRenderableWidget(Button.builder(Component.literal("Submit Answer"), button -> session.submit())
                    .bounds(right - width, y, width, 20).build()).active = session.selectedOptionId().isPresent();
            case SUBMITTING -> addRenderableWidget(Button.builder(Component.literal("Sending..."), button -> { })
                    .bounds(right - width, y, width, 20).build()).active = false;
            case FEEDBACK -> addRenderableWidget(Button.builder(Component.literal("Continue"), button -> session.continueAfterFeedback())
                    .bounds(right - width, y, width, 20).build());
            case UNRESOLVED, FAILED -> {
                boolean offline = connection.state() != ConnectionManager.State.ONLINE;
                if (phase == Phase.UNRESOLVED && session.trouble() == Trouble.SIGN_IN_NEEDED) offline = false;
                if (offline && connection.canRetry() || connection.checking()) {
                    addRenderableWidget(Button.builder(Component.literal(connection.checking() ? "Checking..." : "Retry Connection"),
                            button -> connection.retry()).bounds(right - width, y, width, 20).build()).active = connection.canRetry();
                } else if (session.canRetry()) {
                    addRenderableWidget(Button.builder(Component.literal("Retry"), button -> session.retry())
                            .bounds(right - width, y, width, 20).build());
                } else {
                    addRenderableWidget(Button.builder(Component.literal("Assignments"), button -> onClose())
                            .bounds(right - width, y, width, 20).build());
                }
            }
            case COMPLETED -> {
                addRenderableWidget(Button.builder(Component.literal("Recharge Practice"), button ->
                        open(this, parent, session.content(), true)).bounds(second, y, width, 20).build());
                addRenderableWidget(Button.builder(Component.literal("Assignments"), button -> onClose())
                        .bounds(right - width, y, width, 20).build());
            }
            case PRACTICE_DONE -> {
                addRenderableWidget(Button.builder(Component.literal("Practice Again"), button -> session.restartPractice())
                        .bounds(second, y, width, 20).build());
                addRenderableWidget(Button.builder(Component.literal("Assignments"), button -> onClose())
                        .bounds(right - width, y, width, 20).build());
            }
            case LOADING -> { }
        }
    }

    @Override
    protected void extractWindowBackground(GuiGraphicsExtractor graphics) {
        graphics.fill(left + 3, top + 4, left + panelWidth + 3, top + panelHeight + 4, 0x55101E25);
        graphics.fill(left, top, left + panelWidth, top + panelHeight, 0xFFFFFFFF);
        graphics.outline(left, top, panelWidth, panelHeight, AssignmentStyle.BORDER);
        graphics.fill(left, top, left + panelWidth, top + 3, AssignmentStyle.ACCENT);
        graphics.text(font, title, left + 14, top + 11, AssignmentStyle.ACCENT, false);
        int positionX = left + 14 + font.width(title) + 12;
        boolean indexFits = positionX + font.width(conceptPosition) < left + panelWidth - 116;
        if (indexFits) graphics.text(font, conceptPosition, positionX, top + 11, AssignmentStyle.MUTED, false);
        String connectionNote = connection.state() == ConnectionManager.State.ONLINE ? "Online" : "Connection lost";
        String subtitle = (indexFits ? "" : conceptPosition + " · ") + session.content().assignment().title() + "  ·  " + connectionNote;
        graphics.text(font, font.plainSubstrByWidth(subtitle, panelWidth - 28), left + 14, top + 29, AssignmentStyle.INK, false);
        graphics.fill(left + 14, top + panelHeight - 34, left + panelWidth - 14, top + panelHeight - 33, AssignmentStyle.BORDER);
        String footer = session.progress().isEmpty() ? "Server XP" : session.totalXp() + " server XP" + (session.recharge() ? "  ·  Practice +0" : "");
        graphics.text(font, footer, left + 14, top + panelHeight - 20, AssignmentStyle.MUTED, false);
    }

    @Override
    public void onClose() {
        if (session.contentStale()) parent.discardOnlineAssignment();
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
