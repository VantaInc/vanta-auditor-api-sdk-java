package com.vanta.vanta_auditor_api.models.errors;

import java.io.IOException;

/**
 * Cause associated with SDK errors when a response body exceeds the configured byte limit.
 * For a modeled synchronous error, see {@link OutboundError#deserializationException()}.
 */
public final class ResponseBodyLimitExceededException extends IOException {
    private static final long serialVersionUID = 1L;

    private final int limitBytes;

    public ResponseBodyLimitExceededException(int limitBytes) {
        super("Response body exceeds the configured limit of " + limitBytes + " bytes");
        this.limitBytes = limitBytes;
    }

    public int limitBytes() {
        return limitBytes;
    }
}
