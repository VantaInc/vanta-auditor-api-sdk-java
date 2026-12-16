package com.vanta.vanta_auditor_api.utils;

import com.vanta.vanta_auditor_api.models.errors.APIException;
import com.vanta.vanta_auditor_api.models.errors.AsyncAPIException;
import com.vanta.vanta_auditor_api.models.errors.ResponseBodyLimitExceededException;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;

final class ResponseBodyLimit {
    static final int DEFAULT_BYTES = 16 * 1024 * 1024;
    private static final int MAX_BYTES = Integer.MAX_VALUE - 8;

    private final int maxBytes;

    ResponseBodyLimit(int maxBytes) {
        if (maxBytes < 1 || maxBytes > MAX_BYTES) {
            throw new IllegalArgumentException("maxResponseBodyBytes must be between 1 and " + MAX_BYTES);
        }
        this.maxBytes = maxBytes;
    }

    HttpResponse<InputStream> wrapStream(HttpResponse<InputStream> response) {
        if (declaredLengthExceedsLimit(response)) {
            throw rejectStream(response, response.body());
        }
        return new ResponseWithBody<>(response, stream -> stream == null ? null : new BoundedInputStream(response, stream));
    }

    void checkPublisherLength(HttpResponse<Flow.Publisher<List<ByteBuffer>>> response) {
        if (declaredLengthExceedsLimit(response)) {
            throw rejectPublisher(response, () -> cancelBody(response.body()));
        }
    }

    int countBytes(List<ByteBuffer> buffers, int receivedBytes) {
        for (ByteBuffer buffer : buffers) {
            int bytes = buffer.remaining();
            if (bytes > maxBytes - receivedBytes) {
                return -1;
            }
            receivedBytes += bytes;
        }
        return receivedBytes;
    }

    private boolean declaredLengthExceedsLimit(HttpResponse<?> response) {
        int status = response.statusCode();
        // HEAD and 304 responses can carry the length of a representation with no body.
        if ("HEAD".equals(response.request().method()) || status < 200 || status == 204 || status == 205 || status == 304) {
            return false;
        }
        List<String> lengths = response.headers().allValues("Content-Length");
        if (lengths.size() != 1) {
            return false;
        }
        String length = lengths.get(0).trim();
        if (length.isEmpty() || !length.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return false;
        }
        try {
            return Long.parseLong(length) > maxBytes;
        } catch (NumberFormatException e) {
            return true; // A valid decimal larger than Long.MAX_VALUE.
        }
    }

    private APIException rejectStream(HttpResponse<InputStream> response, InputStream stream) {
        ResponseBodyLimitExceededException cause = new ResponseBodyLimitExceededException(maxBytes);
        HttpResponse<InputStream> metadata = new ResponseWithBody<>(response, ignored -> null);
        APIException failure = new APIException(cause.getMessage(), response.statusCode(), null, metadata, cause);
        try {
            stream.close();
        } catch (IOException | RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    AsyncAPIException rejectPublisher(HttpResponse<?> response, Runnable cancel) {
        ResponseBodyLimitExceededException cause = new ResponseBodyLimitExceededException(maxBytes);
        HttpResponse<Blob> metadata = new ResponseWithBody<>(response, ignored -> null);
        AsyncAPIException failure = new AsyncAPIException(cause.getMessage(), response.statusCode(), null, metadata, cause);
        try {
            cancel.run();
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    static void cancelBody(Flow.Publisher<List<ByteBuffer>> source) {
        source.subscribe(new Flow.Subscriber<List<ByteBuffer>>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
            }

            @Override
            public void onNext(List<ByteBuffer> item) {
            }

            @Override
            public void onError(Throwable failure) {
            }

            @Override
            public void onComplete() {
            }
        });
    }

    private final class BoundedInputStream extends InputStream {
        private final HttpResponse<InputStream> response;
        private final InputStream source;
        private int remaining = maxBytes;
        private boolean closed;

        BoundedInputStream(HttpResponse<InputStream> response, InputStream source) {
            this.response = response;
            this.source = source;
        }

        @Override
        public int read() throws IOException {
            checkOpen();
            int next = source.read();
            if (next >= 0) {
                if (remaining == 0) {
                    throw rejectStream(response, this);
                }
                remaining--;
            }
            return next;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) {
                return 0;
            }
            checkOpen();
            if (remaining == 0) {
                return read(); // Probe for EOF without exposing any excess byte.
            }
            int read = source.read(bytes, offset, Math.min(length, remaining));
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public int available() throws IOException {
            checkOpen();
            return Math.min(remaining, source.available());
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                source.close();
            }
        }

        private void checkOpen() throws IOException {
            if (closed) {
                throw new IOException("Response body is closed");
            }
        }
    }
}
