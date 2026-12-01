package com.mineledger.backend;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import com.mineledger.backend.RemoteCurriculum.*;
import com.mineledger.backend.auth.AccountApi;
import com.mineledger.backend.auth.AuthSettings;
import com.mineledger.backend.online.ProfileApi;
import com.mineledger.backend.online.ProgressApi;
import com.mineledger.backend.online.RemoteProfile;
import com.mineledger.backend.online.RemoteProgress;

/**
 * HTTP transport for the FastAPI backend. No Minecraft or GUI types; nothing here blocks the calling thread.
 * Requests and response parsing run on two daemon worker threads. Redirects are not followed, so an
 * {@code Authorization} header can never be forwarded to another host. Nothing here logs.
 */
public final class BackendClient implements CurriculumApi, AccountApi, ProgressApi, ProfileApi, AutoCloseable {
    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final AtomicInteger THREADS = new AtomicInteger();

    private final String baseUrl;
    private final Duration requestTimeout;
    private final Duration deadline;
    private final ExecutorService executor;
    private final HttpClient http;

    public BackendClient(BackendConfig config) {
        baseUrl = config.baseUrl().toString();
        requestTimeout = config.requestTimeout();
        // HttpRequest.timeout stops at the response headers on some JDKs; this bounds the whole exchange.
        deadline = config.connectTimeout().plus(config.requestTimeout()).plusMillis(500);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "MineLedger-Backend-" + THREADS.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        executor = pool;
        http = HttpClient.newBuilder().executor(executor).connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override public CompletableFuture<Health> health() { return get("/health", BackendJson::health); }
    @Override public CompletableFuture<Meta> meta() { return get("/api/v1/meta", BackendJson::meta); }
    @Override public CompletableFuture<List<CourseSummary>> courses() { return get("/api/v1/courses", BackendJson::courses); }
    @Override public CompletableFuture<CourseDetail> course(String id) { return get("/api/v1/courses/" + segment(id), BackendJson::course); }
    @Override public CompletableFuture<UnitDetail> unit(String id) { return get("/api/v1/units/" + segment(id), BackendJson::unit); }
    @Override public CompletableFuture<AssignmentDetail> assignment(String id) {
        return get("/api/v1/assignments/" + segment(id), BackendJson::assignment);
    }
    @Override public CompletableFuture<ConceptDetail> concept(String id) { return get("/api/v1/concepts/" + segment(id), BackendJson::concept); }
    @Override public CompletableFuture<AssignmentQuestions> assignmentQuestions(String id) {
        return get("/api/v1/assignments/" + segment(id) + "/questions", BackendJson::questions);
    }

    @Override public CompletableFuture<Optional<AuthSettings>> authSettings() { return get("/api/v1/auth/config", BackendJson::authSettings); }

    /** Like every authenticated request here, this carries the access token to the configured server and nowhere else. */
    @Override public CompletableFuture<RemoteUser> me(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) return CompletableFuture.failedFuture(new IllegalArgumentException("An access token is required"));
        return get("/api/v1/users/me", accessToken, BackendJson::user);
    }

    @Override public CompletableFuture<RemoteProgress.Summary> progress(String accessToken) {
        if (blank(accessToken)) return CompletableFuture.failedFuture(new IllegalArgumentException("An access token is required"));
        return get("/api/v1/progress", accessToken, BackendJson::progressSummary);
    }

    /**
     * The request that records an answer on the server. The idempotency key travels as a header, so
     * sending this exact request again can never record or reward the answer a second time.
     */
    @Override public CompletableFuture<RemoteProgress.SubmissionResult> submit(String accessToken, String questionId, String optionId,
            String idempotencyKey, boolean recharge, Optional<String> revision) {
        if (blank(accessToken) || blank(optionId) || blank(idempotencyKey)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("A token, an answer and an idempotency key are required"));
        }
        com.google.gson.JsonObject body = new com.google.gson.JsonObject();
        body.addProperty("selected_option_id", optionId);
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/questions/" + segment(questionId)
                    + (recharge ? "/recharge-submissions" : "/submissions")))
                    .header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            revision.ifPresent(value -> request.header("X-Curriculum-Revision", value));
            return send(request, accessToken, BackendJson::submissionResult);
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(BackendException.from(exception));
        }
    }

    @Override public CompletableFuture<RemoteProfile> profile(String accessToken) {
        if (blank(accessToken)) return CompletableFuture.failedFuture(new IllegalArgumentException("An access token is required"));
        return get("/api/v1/users/me/profile", accessToken, BackendJson::profile);
    }

    /**
     * Saves the caller's own display name. The body holds that one field: there is no user ID, role or email
     * to send, so none can be claimed. A PUT, so repeating it after a lost reply changes nothing further.
     */
    @Override public CompletableFuture<RemoteProfile> saveProfile(String accessToken, String displayName) {
        if (blank(accessToken) || blank(displayName)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("A token and a display name are required"));
        }
        com.google.gson.JsonObject body = new com.google.gson.JsonObject();
        body.addProperty("display_name", displayName);
        try {
            return send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/users/me/profile")).header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)), accessToken, BackendJson::profile);
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(BackendException.from(exception));
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static String segment(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("An entity ID is required");
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private <T> CompletableFuture<T> get(String path, Function<String, T> parser) { return get(path, null, parser); }

    private <T> CompletableFuture<T> get(String path, String bearerToken, Function<String, T> parser) {
        try {
            return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET(), bearerToken, parser);
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(BackendException.from(exception));
        }
    }

    private <T> CompletableFuture<T> send(HttpRequest.Builder builder, String bearerToken, Function<String, T> parser) {
        CompletableFuture<HttpResponse<byte[]>> exchange;
        try {
            builder.timeout(requestTimeout).header("Accept", "application/json");
            if (bearerToken != null) builder.header("Authorization", "Bearer " + bearerToken);
            exchange = http.sendAsync(builder.build(), CappedBody.upTo(MAX_RESPONSE_BYTES));
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(BackendException.from(exception));
        }
        return exchange.copy().orTimeout(deadline.toMillis(), TimeUnit.MILLISECONDS).handleAsync((response, failure) -> {
            if (failure != null) {
                exchange.cancel(true);
                throw BackendException.from(failure);
            }
            return parser.apply(body(response));
        }, executor);
    }

    private static String body(HttpResponse<byte[]> response) {
        byte[] bytes = response.body();
        if (bytes.length > MAX_RESPONSE_BYTES) throw BackendException.malformed("the response is too large");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            if (response.statusCode() == 200) throw BackendException.malformed("the response is not UTF-8 text");
            text = "";
        }
        int status = response.statusCode();
        if (status != 200) {
            Optional<String> detail = BackendJson.errorDetail(text);
            throw new BackendException(BackendException.Kind.HTTP_STATUS, status,
                    "The backend answered HTTP " + status + detail.map(message -> ": " + message).orElse(""), null, detail.orElse(null));
        }
        return text;
    }

    /** Abandons in-flight requests; their futures fail instead of completing. */
    @Override
    public void close() {
        http.shutdownNow();
        executor.shutdownNow();
    }
}
