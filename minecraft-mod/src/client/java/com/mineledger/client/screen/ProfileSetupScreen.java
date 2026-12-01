package com.mineledger.client.screen;

import com.mineledger.backend.ConnectionManager;
import com.mineledger.backend.auth.AccountApi;
import com.mineledger.backend.auth.SignInManager;
import com.mineledger.backend.online.ProfileSetup;
import com.mineledger.backend.online.RemoteProfile;
import com.mineledger.client.BackendRuntime;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * First-login profile setup, and the same window for editing the profile later. The only thing typed here
 * is a display name. The email line shows what the MineLedger server learned from the sign-in service, and
 * the account type is whatever the server says it is: neither can be chosen or changed in this window.
 * Everything is sent to and decided by the server through {@link ProfileSetup}; nothing is saved locally.
 */
public final class ProfileSetupScreen extends ScaledAppScreen {
    private final Screen parent;
    private final ProfileSetup profile = BackendRuntime.profile();
    private final SignInManager account = BackendRuntime.account();
    private final ConnectionManager connection = BackendRuntime.connection();
    private final Runnable listener = this::changed;
    /** True when the profile was already complete, so this is an edit rather than first-login setup. */
    private final boolean editing;
    private String draft;
    private boolean building;
    private boolean submitted;
    private int panelWidth;
    private int panelHeight;

    ProfileSetupScreen(Screen parent) {
        super(Component.literal("MineLedger"));
        this.parent = parent;
        editing = profile.state() == ProfileSetup.State.READY;
        String start = profile.profile().map(RemoteProfile::startingName).orElse("");
        draft = start.length() > ProfileSetup.MAX_NAME_LENGTH ? start.substring(0, ProfileSetup.MAX_NAME_LENGTH) : start;
    }

    /** Results arrive on the client thread. A finished save, or a sign-in that has ended, closes the window. */
    private void changed() {
        if (building || minecraft.gui.screen() != this) return;
        boolean signedIn = account.state() == SignInManager.State.SIGNED_IN;
        if (!signedIn) profile.clear(); // Never leave one person's profile on screen for the next.
        boolean saved = submitted && !profile.saving() && profile.saveProblem().isEmpty() && profile.state() == ProfileSetup.State.READY;
        if (!signedIn || saved || profile.profile().isEmpty()) {
            onClose();
            return;
        }
        if (!profile.saving()) submitted = false;
        rebuildWidgets();
    }

    @Override
    public void removed() {
        profile.removeListener(listener);
        account.removeListener(listener);
        connection.removeListener(listener);
        super.removed();
    }

    @Override
    protected void init() {
        building = true;
        try {
            profile.addListener(listener);
            account.addListener(listener);
            connection.addListener(listener);
            build();
        } finally {
            building = false;
        }
    }

    private void build() {
        panelWidth = 600;
        int width = panelWidth - 56;
        boolean online = connection.state() == ConnectionManager.State.ONLINE;
        boolean saving = profile.saving();
        RemoteProfile current = profile.profile().orElse(null);
        LinearLayout body = LinearLayout.vertical().spacing(8);

        AssignmentRows.text(body, width, font, editing ? "Change the name MineLedger shows for you."
                : "Welcome to MineLedger. Choose the name your teacher and class will see. You can change it later in Settings.");
        AssignmentRows.text(body, width, font, "Display name (up to " + ProfileSetup.MAX_NAME_LENGTH + " characters)");
        EditBox name = body.addChild(new EditBox(font, 300, 20, Component.literal("Display name")));
        name.setMaxLength(ProfileSetup.MAX_NAME_LENGTH);
        name.setValue(draft);
        name.setEditable(!saving);

        AssignmentRows.text(body, width, font, current != null && current.verifiedEmail().isPresent()
                ? "Email: " + current.verifiedEmail().get() + " (verified by your sign-in service; it cannot be changed here)"
                : "Email: none on file. You do not need one to use MineLedger.");
        boolean teacher = account.account().map(signedIn -> signedIn.user().role() == AccountApi.Role.TEACHER).orElse(false);
        AssignmentRows.text(body, width, font, teacher ? "Account type: Teacher (approved by a MineLedger administrator)."
                : "Account type: Student. Teacher accounts are approved by a MineLedger administrator and cannot be chosen here.");
        AssignmentRows.text(body, width, font, "Your progress and XP are not affected by your profile.");
        profile.saveProblem().ifPresent(message -> AssignmentRows.text(body, width, font, message));
        if (!online) {
            AssignmentRows.text(body, width, font, "The MineLedger server cannot be reached right now, so the profile cannot be saved. "
                    + "Choose " + (editing ? "Cancel" : "Later") + " to carry on; nothing else depends on it.");
        }

        LinearLayout actions = body.addChild(LinearLayout.horizontal().spacing(6));
        Button save = actions.addChild(Button.builder(Component.literal(saving ? "Saving..." : "Save Profile"), button -> {
            submitted = true;
            profile.save(draft);
        }).size(150, 20).build());
        save.active = !saving && online && !draft.isBlank();
        actions.addChild(Button.builder(Component.literal(editing ? "Cancel" : "Later"), button -> onClose()).size(150, 20).build());
        name.setResponder(value -> {
            draft = value;
            save.active = !profile.saving() && connection.state() == ConnectionManager.State.ONLINE && !value.isBlank();
        });

        body.arrangeElements();
        panelHeight = Math.max(200, body.getHeight() + 72);
        fitWindow(panelWidth, panelHeight);
        body.setX(28);
        body.setY(48);
        body.visitWidgets(this::addRenderableWidget);
        if (!saving) setInitialFocus(name);
    }

    @Override
    protected void extractWindowBackground(GuiGraphicsExtractor graphics) {
        graphics.fill(3, 3, panelWidth + 3, panelHeight + 3, 0xFFD5D6DA);
        graphics.fill(0, 0, panelWidth, panelHeight, 0xFFFFFFFF);
        graphics.outline(0, 0, panelWidth, panelHeight, 0xFFCFD1D5);
        graphics.fill(1, 1, panelWidth - 1, 30, 0xFFB6202D);
        graphics.fill(16, 11, 20, 20, 0xFFFFFFFF);
        graphics.text(font, title.getString() + "  ·  " + (editing ? "Edit Profile" : "Profile Setup"), 28, 11, 0xFFFFFFFF, false);
    }

    @Override
    public void onClose() {
        profile.dismissSaveProblem();
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
