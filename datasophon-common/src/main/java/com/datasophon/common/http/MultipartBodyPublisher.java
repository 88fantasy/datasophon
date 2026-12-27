package com.datasophon.common.http;

import java.io.File;
import java.io.FileNotFoundException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Each file remains a file publisher so concatenation can advertise the full content length. */
public final class MultipartBodyPublisher {

    private final String boundary = UUID.randomUUID().toString();
    private final List<BodyPublisher> parts = new ArrayList<>();

    public MultipartBodyPublisher file(String name, File file) throws FileNotFoundException {
        return add(name, "; filename=\"" + quoted(file.getName()) + "\"", "application/octet-stream", BodyPublishers.ofFile(file.toPath()));
    }

    public MultipartBodyPublisher text(String name, String value) {
        return add(name, "", "text/plain; charset=UTF-8", BodyPublishers.ofString(value));
    }

    private MultipartBodyPublisher add(String name, String filename, String type, BodyPublisher body) {
        parts.add(BodyPublishers.ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + quoted(name) + "\"" + filename
                + "\r\nContent-Type: " + type + "\r\n\r\n"));
        parts.add(body);
        parts.add(BodyPublishers.ofString("\r\n"));
        return this;
    }

    private static String quoted(String value) {
        if (value.contains("\r") || value.contains("\n")) {
            throw new IllegalArgumentException("Invalid multipart field");
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public HttpRequest post(HttpRequest.Builder request) {
        var body = new ArrayList<>(parts);
        body.add(BodyPublishers.ofString("--" + boundary + "--\r\n"));
        return request.header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(BodyPublishers.concat(body.toArray(BodyPublisher[]::new))).build();
    }
}
