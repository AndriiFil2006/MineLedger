package com.mineledger.backend.online;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import com.mineledger.backend.BackendException;
import com.mineledger.backend.auth.AuthException;

/** Runs a request with the signed-in user's access token, renewing the token once if the server rejects it. */
final class Authorized {
    /**
     * Call on the owner thread. If the server answers 401, a new token is obtained and the same request is
     * made once more: {@code request} is invoked again unchanged, so a submission keeps its idempotency key.
     * A second 401 is returned to the caller.
     */
    static <T> CompletableFuture<T> call(TokenSource tokens, Executor ownerThread, Function<String, CompletableFuture<T>> request) {
        CompletableFuture<T> first;
        try {
            first = tokens.accessToken().thenCompose(request);
        } catch (RuntimeException exception) {
            first = CompletableFuture.failedFuture(exception);
        }
        // The token source belongs to the owner thread, so the renewal is started there.
        return first.exceptionallyComposeAsync(failure -> {
            if (status(failure) != 401) return CompletableFuture.failedFuture(failure);
            return tokens.renewedAccessToken().thenCompose(request);
        }, ownerThread);
    }

    /** The HTTP status the MineLedger server answered with, or 0 if it did not answer. */
    static int status(Throwable failure) {
        return AuthException.unwrap(failure) instanceof BackendException known && known.kind() == BackendException.Kind.HTTP_STATUS
                ? known.status() : 0;
    }

    private Authorized() { }
}
