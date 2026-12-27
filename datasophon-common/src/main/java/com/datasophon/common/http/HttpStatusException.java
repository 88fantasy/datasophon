package com.datasophon.common.http;

import java.io.IOException;

/** Never include the URL, headers or an untrusted response body in an error. */
public final class HttpStatusException extends IOException {

    private final int statusCode;

    public HttpStatusException(int statusCode) {
        super("Unexpected HTTP status " + statusCode);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
