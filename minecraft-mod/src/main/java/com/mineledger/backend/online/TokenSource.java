package com.mineledger.backend.online;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Where authenticated requests get their access token: the signed-in account. Implemented by
 * {@code SignInManager}. Call on the owner thread; futures complete on the owner thread and fail with an
 * {@code AuthException} when nobody is signed in or the session has ended.
 */
public interface TokenSource {
    /** The signed-in user's server ID, if anyone is signed in. Used to tell one student's saved state from another's. */
    Optional<String> userId();

    /** A token that is valid now, renewed first if it is about to expire. */
    CompletableFuture<String> accessToken();

    /** A new token, for when the server has just rejected the current one. */
    CompletableFuture<String> renewedAccessToken();
}
