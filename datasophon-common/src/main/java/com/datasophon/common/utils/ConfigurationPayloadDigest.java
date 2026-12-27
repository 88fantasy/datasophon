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

package com.datasophon.common.utils;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** Canonical digest of the frozen ConfigureServiceRole wire payload, shared by Master and Worker. */
public final class ConfigurationPayloadDigest {

    private ConfigurationPayloadDigest() {
    }

    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public static String sha256(String jsonPayload, String configMapJson) throws IOException {
        Map<String, Object> payload = CANONICAL.readValue(jsonPayload, new TypeReference<>() {
        });
        List<Map<String, Object>> files = CANONICAL.readValue(configMapJson, new TypeReference<>() {
        });
        files.sort(Comparator.comparing(file -> (String) ((Map<?, ?>) file.get("generators")).get("filename")));
        for (var file : files) {
            if (file.get("configs") instanceof List<?> configs) {
                // Preserve the relative order of duplicate keys and the order of arrays inside each value.
                configs.sort(Comparator.comparing(item -> Objects.toString(((Map<?, ?>) item).get("name"), ""))
                        .thenComparing(item -> Objects.toString(((Map<?, ?>) item).get("key"), "")));
            }
        }
        byte[] bytes = CANONICAL.writeValueAsBytes(List.of(payload, files));
        return Sha256Utils.sha256Hex(bytes);
    }
}
