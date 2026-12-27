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

package com.datasophon.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceConfig;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

class ConfigureServiceHandlerRedactionTest {

    @Test
    void replacePlaceholderRedactsSensitiveNamesRegardlessOfType() throws Exception {
        ConfigureServiceHandler handler = new ConfigureServiceHandler("DS", "ApiServer");
        Logger logger = mock(Logger.class);
        handler.setLogger(logger);
        Method method = ConfigureServiceHandler.class.getDeclaredMethod("replacePlaceholder", ServiceConfig.class, Map.class);
        method.setAccessible(true);

        for (String name : new String[]{"dbPassword", "mysql_passwd", "apiSecret", "apiToken", "userAccessKey",
                "s3.access.key", "privateKey", "DB_PASSWORD", "aws_access_key", "private_key", "secret_key"}) {
            ServiceConfig config = new ServiceConfig();
            config.setName(name);
            config.setType(Constants.INPUT);
            config.setValue("credential-value");
            method.invoke(handler, config, Map.of());

            assertEquals("credential-value", config.getValue());
            verify(logger).info("config {} set value to {}", name, "<redacted>");
        }

        ServiceConfig hostname = new ServiceConfig();
        hostname.setName("hostname");
        hostname.setType(Constants.INPUT);
        hostname.setValue("ddh-01");
        method.invoke(handler, hostname, Map.of());
        verify(logger).info("config {} set value to {}", "hostname", "<redacted>");
        assertEquals("ddh-01", hostname.getValue());
    }

    @Test
    void replacePlaceholderRedactsSensitiveKeysInsideCustomGroups() throws Exception {
        ConfigureServiceHandler handler = new ConfigureServiceHandler("DS", "ApiServer");
        Logger logger = mock(Logger.class);
        handler.setLogger(logger);
        Method method = ConfigureServiceHandler.class.getDeclaredMethod("replacePlaceholder", ServiceConfig.class, Map.class);
        method.setAccessible(true);

        ServiceConfig config = new ServiceConfig();
        config.setName("custom.xxx.properties");
        config.setType(Constants.INPUT);
        config.setValue(List.of(Map.of(
                "password", "plain-secret",
                "host", "db",
                "nested", Map.of("private_key", "key-material", "port", "3306"))));
        method.invoke(handler, config, Map.of());

        ArgumentCaptor<Object> logged = ArgumentCaptor.forClass(Object.class);
        verify(logger).info(eq("config {} set value to {}"), eq("custom.xxx.properties"), logged.capture());
        String text = String.valueOf(logged.getValue());
        assertTrue(text.contains("<redacted>"));
        assertFalse(text.contains("db"));
        assertFalse(text.contains("3306"));
        assertFalse(text.contains("plain-secret"));
        assertFalse(text.contains("key-material"));
        assertEquals(List.of(Map.of(
                "password", "plain-secret",
                "host", "db",
                "nested", Map.of("private_key", "key-material", "port", "3306"))), config.getValue());
    }
}
