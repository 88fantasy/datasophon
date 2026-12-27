package com.datasophon.worker.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class FreemakerUtilsTest {

    @Test
    void renderedValuesStayOutOfDebugLogs(@TempDir Path output) throws Exception {
        String passwordMarker = java.util.UUID.randomUUID().toString();
        String opaqueMarker = java.util.UUID.randomUUID().toString();
        var generator = new Generators();
        generator.setConfigFormat("yaml");
        generator.setFilename("config.yaml");
        generator.setOutputDirectory(output.toString());
        generator.setIncludeParams(List.of("opaque", "password"));
        var value = new ServiceConfig();
        value.setName("opaque");
        value.setValue(opaqueMarker);
        var password = new ServiceConfig();
        password.setName("password");
        password.setValue(passwordMarker);

        var logger = (Logger) LoggerFactory.getLogger(FreemakerUtils.class);
        var previous = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(capture);
        String properties = System.setProperty("commonPropertiesLocation", getClass().getResource("/common-test.properties").getPath());
        try {
            FreemakerUtils.generateConfigFile(generator, List.of(value, password), "fixture");
            assertThat(Files.readString(output.resolve("config.yaml"))).contains(opaqueMarker, passwordMarker);
            assertThat(capture.list).isNotEmpty().allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain(opaqueMarker, passwordMarker));
        } finally {
            logger.detachAppender(capture);
            logger.setLevel(previous);
            capture.stop();
            if (properties == null) {
                System.clearProperty("commonPropertiesLocation");
            } else {
                System.setProperty("commonPropertiesLocation", properties);
            }
        }
    }
}
