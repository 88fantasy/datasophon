package com.datasophon.worker.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;

class NacosNamespacesTest {

    @Test
    void matchesOnlyTheExactNamespaceInTheDataArray() throws Exception {
        String response = """
                {"data":[{"namespace":"dev-2"},{"namespace":"部署","namespaceShowName":"dev"}]}
                """;
        assertTrue(NacosNamespaces.contains(response, "部署"));
        assertFalse(NacosNamespaces.contains(response, "dev"));
        assertFalse(NacosNamespaces.contains("{\"data\":[]}", "dev"));
    }

    @Test
    void invalidResponsesMustNotBeInterpretedAsMissingNamespaces() {
        assertThrows(JsonProcessingException.class, () -> NacosNamespaces.contains("{", "prod"));
        assertThrows(IllegalArgumentException.class, () -> NacosNamespaces.contains("{}", "prod"));
        assertThrows(IllegalArgumentException.class, () -> NacosNamespaces.contains("{\"data\":{}}", "prod"));
    }
}
