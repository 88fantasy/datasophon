package com.datasophon.api.load;

import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;

final class DdlTestNodes {
    private DdlTestNodes() {
    }

    static Stream<JsonNode> stream(JsonNode array) {
        if (!array.isArray()) {
            throw new AssertionError("Expected DDL array");
        }
        return StreamSupport.stream(array.spliterator(), false);
    }
}
