package com.datasophon.worker.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class YamlParserTest {

    @Test
    void expandsSparseListsWithoutMovingHigherIndices() {
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("nodes[2].ports[3]", "443");
        flat.put("nodes[0].name", "first");
        flat.put("nodes[2].ports[1]", "80");
        flat.put("nodes[2].enabled", "true");
        var nodes = YamlParser.yamlToMultilayerMap(YamlParser.flattenedMapToYaml(flat)).get("nodes");
        assertEquals(Arrays.asList(Map.of("name", "first"), null,
                Map.of("ports", Arrays.asList(null, 80, null, 443), "enabled", "true")), nodes);
    }

    @Test
    void handlesConsecutiveIndicesAndTypedScalars() {
        Map<String, Object> flat = Map.of("matrix[1][2]", "true", "matrix[1][0]", "1.5", "matrix[0][0]", "-3");
        var result = YamlParser.yamlToMultilayerMap(YamlParser.flattenedMapToYaml(flat));
        assertEquals(List.of(List.of(-3), Arrays.asList(1.5, null, true)), result.get("matrix"));
    }

    @Test
    void rejectsNegativeIndices() {
        assertThrows(IndexOutOfBoundsException.class, () -> YamlParser.flattenedMapToYaml(Map.of("items[-1]", "x")));
    }
}
