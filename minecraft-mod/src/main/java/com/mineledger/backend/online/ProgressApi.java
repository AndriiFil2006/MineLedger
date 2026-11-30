package com.mineledger.backend.online;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The MineLedger server's authenticated student operations. Asynchronous: calls return at once and futures
 * fail with a {@code BackendException}. Every call needs a current access token; the student is whoever
 * that token belongs to, and no call can name another user.
 */
public interface ProgressApi {
    /** {@code GET /api/v1/progress} */
    CompletableFuture<RemoteProgress.Summary> progress(String accessToken);

    /**
     * {@code POST /api/v1/questions/{id}/submissions} or {@code .../recharge-submissions}.
     *
     * @param idempotencyKey identifies this attempt. Sending the same key again returns the first result
     *                       instead of recording or rewarding the answer twice.
     * @param revision       the curriculum revision the question was loaded from, if the server gave one
     */
    CompletableFuture<RemoteProgress.SubmissionResult> submit(String accessToken, String questionId, String optionId,
            String idempotencyKey, boolean recharge, Optional<String> revision);
}
