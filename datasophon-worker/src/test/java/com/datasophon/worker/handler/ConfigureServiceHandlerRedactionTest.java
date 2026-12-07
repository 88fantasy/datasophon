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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceConfig;

import java.lang.reflect.Method;
import java.util.Map;

import org.junit.jupiter.api.Test;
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
                "s3.access.key", "privateKey", "DB_PASSWORD"}) {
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
        verify(logger).info("config {} set value to {}", "hostname", "ddh-01");
    }
}
