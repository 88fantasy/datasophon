package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.datasophon.common.k8s.spec.docker.DockerManifestEntry;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class JacksonUtilsTest {
    @Test
    void bindsCapitalizedDockerManifestProperties() {
        var manifest = JacksonUtils.readList("""
                [{"Config":"config.json","RepoTags":["image:v1"],"Layers":["layer.tar"]}]""", DockerManifestEntry.class);
        assertEquals("config.json", manifest.getFirst().getConfig());
        assertEquals(List.of("image:v1"), manifest.getFirst().getRepoTags());
        assertEquals(List.of("layer.tar"), manifest.getFirst().getLayers());
    }

    @Test
    void sharedMapperKeepsDateFormatUnderConcurrentUse() throws Exception {
        var mapper = JacksonUtils.getInstance();
        var time = LocalDateTime.of(2024, 2, 29, 17, 3, 2);
        assertEquals("\"2024-02-29T17:03:02\"", mapper.writeValueAsString(time));
        assertEquals(time, mapper.readValue("\"2024-02-29T17:03:02\"", LocalDateTime.class));
        IntStream.range(0, 512).parallel().forEach(day -> {
            assertSame(mapper, JacksonUtils.getInstance());
            Date instant = new Date(day * 86400_000L - 8 * 3600_000L);
            String expected = "\"" + LocalDate.ofEpochDay(day) + "\"";
            assertEquals(expected, JacksonUtils.write(instant));
            assertEquals(instant, JacksonUtils.read(expected, Date.class));
        });
    }
}
