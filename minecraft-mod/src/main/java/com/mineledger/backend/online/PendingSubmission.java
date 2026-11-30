package com.mineledger.backend.online;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.UUID;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * An answer that has been sent, or is about to be, and whose outcome the client does not yet know.
 *
 * <p>The idempotency key is created once, with the attempt, and never changes: every retry of this
 * attempt sends the same key, so the server records and rewards it at most once however many times it
 * is sent. The record holds no token and no credential, only what was chosen and the key.
 */
public record PendingSubmission(String userId, String assignmentId, String questionId, String optionId, boolean recharge,
        String idempotencyKey, Optional<String> revision) {
    public PendingSubmission {
        for (String required : new String[] {userId, assignmentId, questionId, optionId, idempotencyKey}) {
            if (required == null || required.isBlank()) throw new IllegalArgumentException("A pending submission needs every field");
        }
        if (!idempotencyKey.matches("[A-Za-z0-9_-]{16,128}")) throw new IllegalArgumentException("Invalid idempotency key");
    }

    /** A new attempt with a fresh random key. */
    public static PendingSubmission create(String userId, String assignmentId, String questionId, String optionId, boolean recharge,
            Optional<String> revision) {
        return new PendingSubmission(userId, assignmentId, questionId, optionId, recharge, UUID.randomUUID().toString(), revision);
    }

    /**
     * Keeps the unresolved attempt across screens and game restarts, one per signed-in user, so it can be
     * reconciled with the server before anything else is submitted.
     */
    public interface Store {
        Optional<PendingSubmission> load(String userId);

        /** @throws IOException if it could not be written; the attempt is then only remembered until the game closes */
        void save(PendingSubmission pending) throws IOException;

        void clear(String userId);

        /** Remembers for this game session only. */
        static Store inMemory() {
            return new Store() {
                private final java.util.Map<String, PendingSubmission> pending = new java.util.HashMap<>();
                @Override public Optional<PendingSubmission> load(String userId) { return Optional.ofNullable(pending.get(userId)); }
                @Override public void save(PendingSubmission value) { pending.put(value.userId(), value); }
                @Override public void clear(String userId) { pending.remove(userId); }
            };
        }

        /**
         * {@code <game directory>/mineledger/pending/<user id>.json}. Separate from local practice progress
         * and from the sign-in session file, and never contains a token.
         */
        static Store files(Path gameDirectory) {
            Path directory = gameDirectory.resolve("mineledger").resolve("pending");
            return new Store() {
                private Optional<Path> file(String userId) {
                    // User IDs are server UUIDs; anything else never becomes a file name.
                    return userId != null && userId.matches("[0-9a-f-]{36}") ? Optional.of(directory.resolve(userId + ".json")) : Optional.empty();
                }

                @Override
                public Optional<PendingSubmission> load(String userId) {
                    try {
                        Optional<Path> file = file(userId);
                        if (file.isEmpty() || !Files.isRegularFile(file.get()) || Files.size(file.get()) > 16 * 1024) return Optional.empty();
                        JsonObject json = JsonParser.parseString(Files.readString(file.get(), StandardCharsets.UTF_8)).getAsJsonObject();
                        if (!"1".equals(text(json, "version")) || !userId.equals(text(json, "user_id"))) return Optional.empty();
                        JsonElement recharge = json.get("recharge");
                        return Optional.of(new PendingSubmission(userId, text(json, "assignment_id"), text(json, "question_id"),
                                text(json, "option_id"), recharge != null && recharge.getAsBoolean(), text(json, "idempotency_key"),
                                Optional.ofNullable(text(json, "revision"))));
                    } catch (IOException | RuntimeException exception) {
                        return Optional.empty(); // Unreadable means nothing to reconcile; the server's progress is still the truth.
                    }
                }

                @Override
                public void save(PendingSubmission pending) throws IOException {
                    Path file = file(pending.userId()).orElseThrow(() -> new IOException("not a user ID"));
                    JsonObject json = new JsonObject();
                    json.addProperty("version", 1);
                    json.addProperty("user_id", pending.userId());
                    json.addProperty("assignment_id", pending.assignmentId());
                    json.addProperty("question_id", pending.questionId());
                    json.addProperty("option_id", pending.optionId());
                    json.addProperty("recharge", pending.recharge());
                    json.addProperty("idempotency_key", pending.idempotencyKey());
                    pending.revision().ifPresent(revision -> json.addProperty("revision", revision));
                    Files.createDirectories(directory);
                    Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
                    Files.writeString(temporary, json.toString(), StandardCharsets.UTF_8);
                    try {
                        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException exception) {
                        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                }

                @Override
                public void clear(String userId) {
                    try {
                        Optional<Path> file = file(userId);
                        if (file.isPresent()) Files.deleteIfExists(file.get());
                    } catch (IOException | RuntimeException ignored) {
                        // A leftover file is only ever replayed with its own key, which the server deduplicates.
                    }
                }

                private static String text(JsonObject json, String key) {
                    JsonElement value = json.get(key);
                    if (value == null || !value.isJsonPrimitive()) return null;
                    String text = value.getAsString();
                    return text.isBlank() ? null : text;
                }
            };
        }
    }
}
