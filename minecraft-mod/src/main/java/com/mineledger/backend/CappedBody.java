package com.mineledger.backend;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Reads a response body into memory, but never more than a fixed number of bytes: a server that keeps
 * sending cannot exhaust the game's heap. A body longer than the cap is cut off at {@code maxBytes + 1}
 * bytes and the connection is abandoned, so callers detect it with {@code body.length > maxBytes}.
 */
public final class CappedBody {
    public static HttpResponse.BodyHandler<byte[]> upTo(int maxBytes) {
        if (maxBytes < 0 || maxBytes == Integer.MAX_VALUE) throw new IllegalArgumentException("maxBytes is out of range");
        return responseInfo -> new Subscriber(maxBytes + 1);
    }

    private static final class Subscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        private Subscriber(int limit) { this.limit = limit; }

        @Override public CompletionStage<byte[]> getBody() { return result; }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                int take = Math.min(buffer.remaining(), limit - bytes.size());
                byte[] chunk = new byte[take];
                buffer.get(chunk);
                bytes.write(chunk, 0, take);
                if (bytes.size() >= limit) {
                    subscription.cancel();
                    result.complete(bytes.toByteArray());
                    return;
                }
            }
        }

        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }

        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }

    private CappedBody() { }
}
