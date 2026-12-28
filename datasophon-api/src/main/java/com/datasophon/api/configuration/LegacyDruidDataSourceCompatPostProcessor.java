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

import org.apache.commons.logging.Log;

import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import com.zaxxer.hikari.HikariDataSource;

/** 在外部配置加载后、Spring Boot 将数据源类型绑定为 Class 之前兼容存量配置。 */
public class LegacyDruidDataSourceCompatPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final String TYPE = "spring.datasource.type";
    private static final String LEGACY_TYPE = "com.alibaba.druid.pool.DruidDataSource";

    private final Log log;

    public LegacyDruidDataSourceCompatPostProcessor(DeferredLogFactory logs) {
        log = logs.getLog(getClass());
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String type = environment.getProperty(TYPE);
        if (type != null && LEGACY_TYPE.equals(type.trim())) {
            environment.getPropertySources().addFirst(new MapPropertySource(
                    "legacyDruidDataSourceCompat", Map.of(TYPE, HikariDataSource.class.getName())));
            log.warn("Legacy " + TYPE + "=" + LEGACY_TYPE + " automatically mapped to HikariCP ("
                    + HikariDataSource.class.getName() + ")");
        }
    }
}
