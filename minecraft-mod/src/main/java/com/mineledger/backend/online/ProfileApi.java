package com.mineledger.backend.online;

import java.util.concurrent.CompletableFuture;

/**
 * The MineLedger server's profile operations. Asynchronous: calls return at once and futures fail with a
 * {@code BackendException}. The profile is always that of whoever the access token belongs to; no call
 * can name another user, and nothing here can state a role, an email address or a user ID.
 */
public interface ProfileApi {
    /** {@code GET /api/v1/users/me/profile}. A person who has not set up a profile gets one that says so, not an error. */
    CompletableFuture<RemoteProfile> profile(String accessToken);

    /**
     * {@code PUT /api/v1/users/me/profile} with the display name and nothing else. Saving completes
     * onboarding. Sending the same request again is harmless: the server keeps one profile per person.
     */
    CompletableFuture<RemoteProfile> saveProfile(String accessToken, String displayName);
}
