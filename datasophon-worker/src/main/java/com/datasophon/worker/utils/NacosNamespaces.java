package com.datasophon.worker.utils;

import com.datasophon.common.utils.JacksonUtils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class NacosNamespaces {

    private static final ObjectMapper MAPPER = JacksonUtils.getInstance();

    private NacosNamespaces() {
    }

    public static boolean contains(String response, String namespace) throws JsonProcessingException {
        JsonNode data = MAPPER.readTree(response).path("data");
        if (!data.isArray()) {
            // An invalid response must not trigger namespace creation.
            throw new IllegalArgumentException("Expected Nacos namespace array in data");
        }
        for (JsonNode item : data) {
            if (item.hasNonNull("namespace") && item.get("namespace").asText().equals(namespace)) {
                return true;
            }
        }
        return false;
    }
}
