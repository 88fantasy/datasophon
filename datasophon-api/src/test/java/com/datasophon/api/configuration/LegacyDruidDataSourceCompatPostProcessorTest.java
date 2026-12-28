/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.DeferredLogs;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

import com.zaxxer.hikari.HikariDataSource;

class LegacyDruidDataSourceCompatPostProcessorTest {

    private final LegacyDruidDataSourceCompatPostProcessor processor =
            new LegacyDruidDataSourceCompatPostProcessor(new DeferredLogs());

    @Test
    void runsAfterExternalConfiguration() {
        assertThat(AnnotationAwareOrderComparator.INSTANCE.compare(processor, new ConfigPropertiesExtend())).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"integration", "config,extra"})
    void startsWithLegacyExternalConfiguration(String profiles, @TempDir Path directory) throws Exception {
        Path config = directory.resolve("application.yml");
        Files.writeString(config, """
                spring:
                  datasource:
                    type: "  com.alibaba.druid.pool.DruidDataSource  "
                    url: jdbc:h2:mem:legacy;MODE=MySQL
                """);

        try (
                var context = new SpringApplicationBuilder(DataSourceAutoConfiguration.class)
                        .web(WebApplicationType.NONE)
                        .run("--spring.config.location=" + config.toUri(), "--spring.profiles.active=" + profiles)) {
            assertThat(context.getEnvironment().getProperty("spring.datasource.type")).isEqualTo(HikariDataSource.class.getName());
            DataSource dataSource = context.getBean(DataSource.class);
            assertThat(dataSource).isInstanceOf(HikariDataSource.class);
            try (var connection = dataSource.getConnection()) {
                assertThat(connection.isValid(1)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "config"})
    void overridesLegacyEnvironmentVariable(String profile) {
        MockEnvironment environment = new MockEnvironment();
        if (!profile.isEmpty()) {
            environment.setActiveProfiles(profile);
        }
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("external",
                Map.of("SPRING_DATASOURCE_TYPE", "com.alibaba.druid.pool.DruidDataSource")));
        processor.postProcessEnvironment(environment, null);
        assertThat(environment.getProperty("spring.datasource.type")).isEqualTo(HikariDataSource.class.getName());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  custom.OtherDataSource  ", "com.alibaba.druid.pool.DruidDataSourceExt"})
    void leavesOtherTypesUntouched(String type) {
        MockEnvironment environment = new MockEnvironment();
        if (type != null) {
            environment.setProperty("spring.datasource.type", type);
        }
        processor.postProcessEnvironment(environment, null);
        assertThat(environment.getProperty("spring.datasource.type")).isEqualTo(type);
    }
}
