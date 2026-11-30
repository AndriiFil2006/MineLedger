package com.mineledger.backend.online;

import static com.mineledger.backend.online.FakeServer.*;
import static org.junit.Assert.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.mineledger.backend.BackendClient;
import com.mineledger.backend.BackendConfig;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.BackendException.Kind;
import com.mineledger.backend.online.RemoteProgress.SubmissionResult;

/** The real HTTP client's authenticated requests, against a loopback server that answers with the real server's bodies. */
public class ProgressClientTest {
    private record Seen(String method, String path, Map<String, String> headers, String body) { }
    private record Reply(int status, String body) { }

    private static final Path PROGRESS = Path.of("..", "shared", "fixtures", "api_progress");
    private static final String SUBMIT = "/api/v1/questions/inventory.shovels/submissions";
    private static final String RECHARGE = "/api/v1/questions/inventory.shovels/recharge-submissions";
    private static final String KEY = "3f2b6c1e-9a4d-4e7f-8b1a-5c6d7e8f9a0b";

    private HttpServer server;
    private BackendClient client;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean stall;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "test-progress-server");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", this::handle);
        server.start();
        client = client(1000, 2000);
        replies.put(SUBMIT, new Reply(200, fixture(PROGRESS, "submission_correct.json")));
        replies.put(RECHARGE, new Reply(200, fixture(PROGRESS, "submission_recharge.json")));
        replies.put("/api/v1/progress", new Reply(200, fixture(PROGRESS, "progress_completed.json")));
    }

    @After
    public void stop() {
        release.countDown();
        client.close();
        server.stop(0);
    }

    private BackendClient client(int connectMillis, int requestMillis) {
        return new BackendClient(new BackendConfig(BackendConfig.Mode.BACKEND, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Duration.ofMillis(connectMillis), Duration.ofMillis(requestMillis)));
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            Map<String, String> headers = new java.util.HashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(java.util.Locale.ROOT), String.join(",", values)));
            String path = exchange.getRequestURI().getRawPath();
            seen.add(new Seen(exchange.getRequestMethod(), path, headers, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            if (stall) release.await();
            Reply reply = replies.getOrDefault(path, new Reply(404, "{\"detail\":\"Not Found\"}"));
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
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

    private CompletableFuture<SubmissionResult> submit() {
        return client.submit("the-access-token", SHOVELS, "shovels.inventory_payable", KEY, false, Optional.of("abc123"));
    }

    @Test
    public void aSubmissionIsAnAuthenticatedPostCarryingOnlyTheChosenOptionAndItsKey() throws Exception {
        SubmissionResult result = await(submit());
        assertTrue(result.correct());
        assertTrue(result.creditEarned());

        Seen request = seen.getFirst();
        assertEquals("POST", request.method());
        assertEquals(SUBMIT, request.path());
        assertEquals("Bearer the-access-token", request.headers().get("authorization"));
        assertEquals(KEY, request.headers().get("idempotency-key"));
        assertEquals("abc123", request.headers().get("x-curriculum-revision"));
        assertTrue(request.headers().get("content-type").startsWith("application/json"));
        assertEquals("The whole body: no user, verdict, XP or completion", "{\"selected_option_id\":\"shovels.inventory_payable\"}", request.body());
        assertEquals(1, seen.size());
    }

    @Test
    public void rechargeGoesToItsOwnEndpointAndTheRevisionHeaderIsOptional() throws Exception {
        SubmissionResult result = await(client.submit("t", SHOVELS, "shovels.inventory_payable", KEY, true, Optional.empty()));
        assertTrue(result.recharge());
        assertEquals(0, result.xpAwarded());
        assertEquals(RECHARGE, seen.getFirst().path());
        assertFalse(seen.getFirst().headers().containsKey("x-curriculum-revision"));
    }

    @Test
    public void sendingTheSameAttemptAgainSendsTheSameKey() throws Exception {
        await(submit());
        await(submit());
        assertEquals(List.of(KEY, KEY), seen.stream().map(request -> request.headers().get("idempotency-key")).toList());
        assertEquals(seen.get(0).body(), seen.get(1).body());
    }

    @Test
    public void progressIsAnAuthenticatedGet() throws Exception {
        RemoteProgress.Summary summary = await(client.progress("the-access-token"));
        assertEquals(40, summary.totalXp());
        assertEquals("GET", seen.getFirst().method());
        assertEquals("/api/v1/progress", seen.getFirst().path());
        assertEquals("Bearer the-access-token", seen.getFirst().headers().get("authorization"));
        assertEquals("", seen.getFirst().body());
    }

    @Test
    public void questionIdsAreEncodedIntoThePath() throws Exception {
        failure(client.submit("t", "weird id/../x?y", "o", KEY, false, Optional.empty()));
        assertEquals("/api/v1/questions/weird%20id%2F..%2Fx%3Fy/submissions", seen.getFirst().path());
    }

    @Test
    public void refusalsAreDistinguishedByStatusAndCarryTheServersExplanation() throws Exception {
        Object[][] cases = {
            {401, "unauthenticated", "Not authenticated"},
            {403, null, "This account is disabled"},
            {409, "submission_locked", "is locked until the earlier concepts are completed"},
            {409, "recharge_locked", "Recharge Practice unlocks"},
            {404, null, "Question not found: inventory.shovels"},
            {422, null, "This idempotency key was already used for a different submission"},
        };
        for (Object[] expected : cases) {
            String body = expected[1] == null ? "{\"detail\":\"" + expected[2] + "\"}" : fixture(PROGRESS, expected[1] + ".json");
            replies.put(SUBMIT, new Reply((Integer) expected[0], body));
            BackendException failure = failure(submit());
            assertEquals(Kind.HTTP_STATUS, failure.kind());
            assertEquals(expected[0], failure.status());
            assertTrue(failure.detail().orElseThrow(), failure.detail().orElseThrow().contains((String) expected[2]));
            assertTrue("The server answered, so it is reachable", failure.backendReachable());
            assertFalse("The token is never part of an error", failure.getMessage().contains("the-access-token"));
        }
    }

    @Test
    public void serverErrorsUnreadableRepliesTimeoutsAndRefusedConnectionsAreToldApart() throws Exception {
        replies.put(SUBMIT, new Reply(500, "Internal Server Error"));
        BackendException error = failure(submit());
        assertEquals(Kind.HTTP_STATUS, error.kind());
        assertEquals(500, error.status());
        assertFalse(error.backendReachable());
        assertEquals(Optional.empty(), error.detail());

        for (String unreadable : List.of("", "not json", "{}", "[]", fixture(PROGRESS, "submission_correct.json").replace("\"status\": \"correct\"", "\"status\": 7"))) {
            replies.put(SUBMIT, new Reply(200, unreadable));
            assertEquals(Kind.MALFORMED_RESPONSE, failure(submit()).kind());
        }

        stall = true;
        BackendClient impatient = client(500, 300);
        try {
            BackendException timeout = failure(impatient.submit("t", SHOVELS, "o", KEY, false, Optional.empty()));
            assertEquals("The request was sent; whether it was recorded is unknown", Kind.TIMEOUT, timeout.kind());
            assertEquals(0, timeout.status());
        } finally {
            stall = false;
            release.countDown();
            impatient.close();
        }

        server.stop(0);
        BackendException refused = failure(submit());
        assertEquals(Kind.UNREACHABLE, refused.kind());
        assertFalse(refused.backendReachable());
    }

    @Test
    public void aSubmissionReturnsAtOnceAndCompletesOffTheCallingThread() throws Exception {
        stall = true;
        long started = System.nanoTime();
        CompletableFuture<SubmissionResult> future = submit();
        assertTrue("The call itself must not wait for the server", (System.nanoTime() - started) / 1_000_000 < 1000);
        assertFalse(future.isDone());
        var thread = future.thenApply(result -> Thread.currentThread());
        stall = false;
        release.countDown();
        await(future);
        assertNotSame(Thread.currentThread(), await(thread));
    }

    @Test
    public void incompleteRequestsAreRefusedBeforeAnythingIsSent() throws Exception {
        for (CompletableFuture<?> future : List.of(
                client.submit("", SHOVELS, "o", KEY, false, Optional.empty()),
                client.submit(null, SHOVELS, "o", KEY, false, Optional.empty()),
                client.submit("t", SHOVELS, "", KEY, false, Optional.empty()),
                client.submit("t", SHOVELS, "o", " ", false, Optional.empty()),
                client.submit("t", " ", "o", KEY, false, Optional.empty()),
                client.progress(" "))) {
            assertTrue(future.isCompletedExceptionally());
        }
        assertTrue(seen.isEmpty());
    }
}
