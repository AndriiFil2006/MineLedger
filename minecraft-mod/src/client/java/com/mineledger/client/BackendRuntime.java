package com.mineledger.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import com.mineledger.MineLedger;
import com.mineledger.backend.BackendClient;
import com.mineledger.backend.BackendConfig;
import com.mineledger.backend.ConnectionManager;
import com.mineledger.backend.auth.AuthSettings;
import com.mineledger.backend.auth.LoopbackCallbackServer;
import com.mineledger.backend.auth.OidcHttpClient;
import com.mineledger.backend.auth.RefreshTokenStore;
import com.mineledger.backend.auth.SignInManager;
import com.mineledger.backend.online.PendingSubmission;
import com.mineledger.backend.online.ProfileApi;
import com.mineledger.backend.online.ProfileSetup;
import com.mineledger.backend.online.ProgressApi;
import com.mineledger.backend.online.ServerProgressView;
import com.mineledger.backend.online.TokenSource;
import java.util.concurrent.CompletableFuture;
import com.mojang.blaze3d.Blaze3D;
import net.minecraft.client.Minecraft;

/**
 * Client-lifetime connection and account state. The preference comes from mineledger/config.json and can be
 * changed in MineLedger Settings without a restart; the backend URL and timeouts are read once at startup.
 * Signing in happens in the player's web browser; nothing about the account is ever written to the log.
 */
public final class BackendRuntime {
    private static ConnectionManager connection;
    private static Optional<String> configProblem = Optional.empty();
    private static BackendClient client;
    private static SignInManager account;
    private static OidcHttpClient identityProvider;
    private static TokenSource tokens;
    private static PendingSubmission.Store pendingSubmissions;
    private static ServerProgressView serverProgress;
    private static ProfileSetup profile;

    static void initialize(Path gameDirectory) {
        BackendConfig.Loaded loaded = BackendConfig.load(gameDirectory);
        BackendConfig config = loaded.config();
        configProblem = loaded.problem();
        configProblem.ifPresent(problem -> MineLedger.LOGGER.warn("MineLedger config: {}", problem));
        Minecraft minecraft = Minecraft.getInstance();
        // The HTTP client is only built if a connection check is ever needed (never in Offline Practice).
        connection = new ConnectionManager(config.mode(), () -> client = new BackendClient(config), minecraft::execute,
                System::currentTimeMillis, preference -> {
                    try {
                        config.withMode(preference).save(gameDirectory);
                        configProblem = Optional.empty();
                        return Optional.empty();
                    } catch (IOException | RuntimeException exception) {
                        MineLedger.LOGGER.warn("MineLedger config could not be saved: {}", exception.toString());
                        return Optional.of("This choice could not be saved, so it only lasts until you close the game.");
                    }
                });
        identityProvider = new OidcHttpClient(config.connectTimeout(), config.requestTimeout());
        // Both HTTP clients are built on first use, so a player who stays in Offline Practice creates neither.
        account = new SignInManager(() -> {
            connection.api();
            return client;
        }, identityProvider, new LoopbackCallbackServer(), Blaze3D::openUri, RefreshTokenStore.file(gameDirectory, config.baseUrl()),
                minecraft::execute, System::currentTimeMillis, AuthSettings.secure(config.baseUrl()));
        // Authenticated requests take their token from the signed-in account and nowhere else.
        tokens = new TokenSource() {
            @Override public Optional<String> userId() { return account.account().map(signedIn -> signedIn.user().id()); }
            @Override public CompletableFuture<String> accessToken() { return account.accessToken(); }
            @Override public CompletableFuture<String> renewedAccessToken() { return account.renewedAccessToken(); }
        };
        pendingSubmissions = PendingSubmission.Store.files(gameDirectory);
        serverProgress = new ServerProgressView(BackendRuntime::progressApi, connection::api, tokens, minecraft::execute);
        profile = new ProfileSetup(BackendRuntime::profileApi, tokens, minecraft::execute);
        MineLedger.LOGGER.info("MineLedger connection preference: {} (server {})", config.mode().key(), config.baseUrl());
    }

    static void shutdown() {
        if (account != null) account.close();
        if (identityProvider != null) identityProvider.close();
        if (client != null) client.close();
    }

    public static ConnectionManager connection() { return connection; }

    /** Who is signed in to the MineLedger server. Independent of the Minecraft profile and of local practice. */
    public static SignInManager account() { return account; }

    /** The signed-in account as a source of access tokens for authenticated requests. */
    public static TokenSource tokens() { return tokens; }

    /** The server's submission and progress operations. Only reached from online screens, never in Offline Practice. */
    public static ProgressApi progressApi() {
        connection.api();
        return client;
    }

    /** Answers whose outcome is not yet known, kept across screens and restarts. Holds no token. */
    public static PendingSubmission.Store pendingSubmissions() { return pendingSubmissions; }

    /** The signed-in student's official progress for the Progress tab. */
    public static ServerProgressView serverProgress() { return serverProgress; }

    /** The signed-in person's profile and first-login setup. Held in memory only; asked of the server after each sign-in. */
    public static ProfileSetup profile() { return profile; }

    private static ProfileApi profileApi() {
        connection.api();
        return client;
    }

    /** Present when the config file was invalid at startup and default settings are in effect. */
    public static Optional<String> configProblem() { return configProblem; }

    private BackendRuntime() { }
}
