package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.model.DAGGraph;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class CollectionUtilsTest {

    public static class Sample {
        public boolean isActive() {
            return true;
        }

        public String getName() {
            return null;
        }

        public void setWriteOnly(String ignored) {
        }
    }

    @Test
    void beanToMapRetainsReadablePropertiesAndAppliesExclusions() {
        var entries = CollectionUtils.getListByExclusion(Arrays.asList(new Sample(), null), null);
        assertEquals(Set.of("active", "name", "class"), entries.getFirst().keySet());
        assertEquals(Sample.class, entries.getFirst().get("class"));
        assertNull(entries.getFirst().get("name"));
        assertTrue(entries.getLast().isEmpty());
        assertEquals(List.of(Map.of("active", true)), CollectionUtils.getListByExclusion(List.of(new Sample()), Set.of("name", "class")));
        assertTrue(CollectionUtils.getListByExclusion(null, Set.of()).isEmpty());
    }

    @Test
    void handlesNullAndEmptyCollections() {
        assertTrue(CollectionUtils.isEmpty(null));
        assertFalse(CollectionUtils.isNotEmpty(List.of()));
        assertTrue(CollectionUtils.isNotEmpty(List.of(1)));
    }

    @Test
    void rootNodesExcludeAllIncomingEdgesWithoutMutatingGraph() {
        DAGGraph<String, String, String> graph = new DAGGraph<>();
        graph.addNode("alone", "isolated");
        assertTrue(graph.addEdge("source", "target", true));
        var roots = graph.getBeginNode();
        assertEquals(Set.of("source", "alone"), Set.copyOf(roots));
        roots.clear();
        assertEquals(3, graph.getNodesCount());
        assertTrue(graph.containsNode("target"));
    }
}
