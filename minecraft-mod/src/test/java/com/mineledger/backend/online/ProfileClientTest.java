package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.fixture;
import static org.junit.Assert.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.mineledger.backend.BackendClient;
import com.mineledger.backend.BackendConfig;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.BackendException.Kind;
import com.mineledger.backend.BackendJson;

/**
 * The profile requests on the wire, and the real server's bodies. {@code shared/fixtures/api_profile} is
 * produced by the backend (backend/tests/test_profiles.py requires the API to keep returning exactly
 * these), so a change to the response shape fails on both sides.
 */
public class ProfileClientTest {
    private record Seen(String method, String path, Map<String, String> headers, String body) { }

    private static final Path FIXTURES = Path.of("..", "shared", "fixtures", "api_profile");
    private static final String PROFILE = "/api/v1/users/me/profile";

    private HttpServer server;
    private BackendClient client;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String reply = body("profile_saved");

    private static String body(String name) { return fixture(FIXTURES, name + ".json"); }

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        client = new BackendClient(new BackendConfig(BackendConfig.Mode.BACKEND, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Duration.ofMillis(1000), Duration.ofMillis(2000)));
    }

    @After
    public void stop() {
        client.close();
        server.stop(0);
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            Map<String, String> headers = new java.util.HashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(java.util.Locale.ROOT), String.join(",", values)));
            seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().toString(), headers,
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        } catch (Exception ignored) {
            // The client under test may have given up on this exchange already.
        }
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(15, TimeUnit.SECONDS); }

    private static BackendException failure(CompletableFuture<?> future) throws Exception {
        try {
            Object value = future.get(15, TimeUnit.SECONDS);
            throw new AssertionError("Expected a failure but received " + value);
        } catch (ExecutionException exception) {
            return BackendException.from(exception);
        }
    }

    // --- Real server bodies --------------------------------------------------------------------------

    @Test
    public void everyFixtureIsOneThisTestKnowsAbout() throws Exception {
        try (Stream<Path> files = Files.list(FIXTURES)) {
            assertEquals(List.of("profile_invalid_name", "profile_new", "profile_no_provider_details", "profile_saved", "profile_unauthenticated"),
                    files.map(file -> file.getFileName().toString().replace(".json", "")).sorted().toList());
        }
    }

    @Test
    public void aNewPersonsProfileOffersTheProvidersNameAndVerifiedEmail() {
        RemoteProfile profile = BackendJson.profile(body("profile_new"));
        assertFalse(profile.onboardingCompleted());
        assertEquals(Optional.empty(), profile.displayName());
        assertEquals(Optional.of("Alex Rivera"), profile.suggestedDisplayName());
        assertEquals(Optional.of("alex@school.example"), profile.verifiedEmail());
        assertEquals("Alex Rivera", profile.startingName());

        RemoteProfile bare = BackendJson.profile(body("profile_no_provider_details"));
        assertEquals(new RemoteProfile(Optional.empty(), Optional.empty(), false, Optional.empty()), bare);
        assertEquals("", bare.startingName());
    }

    @Test
    public void aSavedProfileIsCompleteAndStartsFromTheSavedName() {
        RemoteProfile profile = BackendJson.profile(body("profile_saved"));
        assertTrue(profile.onboardingCompleted());
        assertEquals(Optional.of("Alex Rivera"), profile.displayName());
        assertEquals(Optional.empty(), profile.suggestedDisplayName());
        assertEquals("Alex Rivera", profile.startingName());
    }

    @Test
    public void bodiesThatAreNotAProfileAreRefusedRatherThanGuessedAt() {
        String saved = body("profile_saved");
        for (String unreadable : List.of("", "not json", "[]", "{}", body("profile_unauthenticated"), body("profile_invalid_name"),
                saved.replace("\"onboarding_completed\": true", "\"onboarding_completed\": \"yes\""),
                saved.replace("\"display_name\": \"Alex Rivera\"", "\"display_name\": null"),
                saved.replace("\"display_name\": \"Alex Rivera\"", "\"display_name\": 7"),
                saved.replace("\"verified_email\": \"alex@school.example\"", "\"verified_email\": true"),
                saved.replace("\"suggested_display_name\": null,", ""))) {
            try {
                BackendJson.profile(unreadable);
                fail("Accepted: " + unreadable);
            } catch (BackendException expected) {
                assertEquals(Kind.MALFORMED_RESPONSE, expected.kind());
            }
        }
    }

    @Test
    public void namesAreShownAsOnePlainLineAndUnknownFieldsAreIgnored() {
        String styled = body("profile_saved").replace("Alex Rivera", "§4§lAlex\\u202e Rivera\\n")
                .replace("\"onboarding_completed\"", "\"role\": \"teacher\", \"onboarding_completed\"");
        RemoteProfile profile = BackendJson.profile(styled);
        assertEquals("Formatting codes and direction overrides are dropped", Optional.of("4lAlex Rivera"), profile.displayName());
        assertFalse("A role in a profile body goes nowhere", profile.toString().contains("teacher"));
        assertEquals("", RemoteProfile.plain(" \u0000§​ "));
    }

    // --- Requests ------------------------------------------------------------------------------------

    @Test
    public void readingAProfileIsAnAuthenticatedGetThatNamesNobody() throws Exception {
        reply = body("profile_new");
        assertFalse(await(client.profile("the-access-token")).onboardingCompleted());
        Seen request = seen.getFirst();
        assertEquals("GET", request.method());
        assertEquals("No user ID in the address or a query", PROFILE, request.path());
        assertEquals("Bearer the-access-token", request.headers().get("authorization"));
        assertEquals("", request.body());
        assertEquals(1, seen.size());
    }

    @Test
    public void savingIsAnAuthenticatedPutCarryingOnlyTheDisplayName() throws Exception {
        RemoteProfile saved = await(client.saveProfile("the-access-token", "Alex \"Lex\" Rivera"));
        assertTrue(saved.onboardingCompleted());
        Seen request = seen.getFirst();
        assertEquals("PUT", request.method());
        assertEquals(PROFILE, request.path());
        assertEquals("Bearer the-access-token", request.headers().get("authorization"));
        assertTrue(request.headers().get("content-type").startsWith("application/json"));
        assertEquals("The whole body: no user, role, email or completion flag", "{\"display_name\":\"Alex \\\"Lex\\\" Rivera\"}", request.body());
        assertEquals(1, seen.size());
    }

    @Test
    public void refusalsCarryTheServersExplanationAndNeverTheToken() throws Exception {
        Object[][] cases = {
            {422, body("profile_invalid_name"), "Enter a display name."},
            {401, body("profile_unauthenticated"), "Not authenticated"},
            {403, "{\"detail\":\"This account is disabled\"}", "This account is disabled"},
        };
        for (Object[] expected : cases) {
            status = (Integer) expected[0];
            reply = (String) expected[1];
            for (CompletableFuture<?> request : List.of(client.saveProfile("the-access-token", "Alex"), client.profile("the-access-token"))) {
                BackendException failure = failure(request);
                assertEquals(Kind.HTTP_STATUS, failure.kind());
                assertEquals(expected[0], failure.status());
                assertEquals(Optional.of((String) expected[2]), failure.detail());
                assertTrue(failure.backendReachable());
                assertFalse(failure.getMessage().contains("the-access-token"));
            }
        }
    }

    @Test
    public void aServerThatIsDownIsUnreachableNotAnError() throws Exception {
        server.stop(0);
        assertEquals(Kind.UNREACHABLE, failure(client.profile("t")).kind());
        assertEquals(Kind.UNREACHABLE, failure(client.saveProfile("t", "Alex")).kind());
    }

    @Test
    public void incompleteRequestsAreRefusedBeforeAnythingIsSent() {
        for (CompletableFuture<?> future : List.of(client.profile(""), client.profile(null), client.saveProfile(" ", "Alex"),
                client.saveProfile(null, "Alex"), client.saveProfile("t", ""), client.saveProfile("t", "   "), client.saveProfile("t", null))) {
            assertTrue(future.isCompletedExceptionally());
        }
        assertTrue(seen.isEmpty());
    }
}
