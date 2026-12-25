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

package com.datasophon.api.service.upgrade;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.upgrade.NodePlanEntry;

import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;

/** Shared Jackson codec for strongly-typed upgrade payloads and config JSON structures. */
public final class UpgradeJson {

    private static final ObjectMapper KEY_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public static final ObjectMapper MAPPER = createMapper();

    private static ObjectMapper createMapper() {
        SimpleModule module = new SimpleModule();
        module.addKeySerializer(Generators.class, new JsonSerializer<>() {
            @Override
            public void serialize(Generators value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                gen.writeFieldName(KEY_MAPPER.writeValueAsString(value));
            }
        });
        module.addKeyDeserializer(Generators.class, new KeyDeserializer() {
            @Override
            public Object deserializeKey(String key, DeserializationContext ctxt) throws IOException {
                if (StringUtils.isBlank(key)) {
                    return null;
                }
                return KEY_MAPPER.readValue(key, Generators.class);
            }
        });
        return new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .registerModule(module);
    }

    private UpgradeJson() {
    }

    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new BusinessException("升级 JSON 序列化失败: " + e.getMessage());
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new BusinessException("升级 JSON 反序列化失败: " + e.getMessage());
        }
    }

    public static <T> T fromJson(String json, TypeReference<T> type) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new BusinessException("升级 JSON 反序列化失败: " + e.getMessage());
        }
    }

    public static Map<String, Object> parseObjectOrEmpty(String json) {
        if (StringUtils.isBlank(json)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = MAPPER.readValue(json, new TypeReference<>() {
            });
            return map == null ? new LinkedHashMap<>() : map;
        } catch (JsonProcessingException e) {
            return new LinkedHashMap<>();
        }
    }

    public static List<Map<String, Object>> parseObjectList(String json) {
        if (StringUtils.isBlank(json)) {
            return new ArrayList<>();
        }
        try {
            List<Map<String, Object>> list = MAPPER.readValue(json, new TypeReference<>() {
            });
            return list == null ? new ArrayList<>() : list;
        } catch (JsonProcessingException e) {
            return new ArrayList<>();
        }
    }

    public static Map<String, NodePlanEntry> nodePlan(String json) {
        return fromJson(json, new TypeReference<>() {
        });
    }

    /** Fence membership depends on the persisted keys, even for older plan entry formats. */
    public static Set<String> planHosts(String json) {
        return parseObjectOrEmpty(json).keySet();
    }

    public static Map<Generators, List<ServiceConfig>> parseConfigFileMap(String configFileJson) {
        Map<Generators, List<ServiceConfig>> result = new LinkedHashMap<>();
        if (StringUtils.isBlank(configFileJson)) {
            return result;
        }
        String trimmed = configFileJson.strip();
        try {
            if (trimmed.startsWith("{{")) {
                return parseUnquotedObjectKeyConfigFileMap(trimmed);
            }
            JsonNode root = MAPPER.readTree(trimmed);
            if (root == null) {
                return result;
            }
            if (root.isArray()) {
                for (JsonNode entry : root) {
                    Generators generator = MAPPER.treeToValue(entry.get("generator"), Generators.class);
                    List<ServiceConfig> configs = MAPPER.convertValue(entry.get("configs"), new TypeReference<>() {
                    });
                    result.put(generator, configs == null ? List.of() : configs);
                }
                return result;
            }
            if (root.isObject()) {
                var fields = root.fields();
                while (fields.hasNext()) {
                    var field = fields.next();
                    Generators generator = MAPPER.readValue(field.getKey(), Generators.class);
                    List<ServiceConfig> configs = MAPPER.convertValue(field.getValue(), new TypeReference<>() {
                    });
                    result.put(generator, configs == null ? List.of() : configs);
                }
                return result;
            }
            throw new BusinessException("配置文件 JSON 结构无效");
        } catch (JsonProcessingException e) {
            throw new BusinessException("配置文件 JSON 解析失败: " + e.getMessage());
        }
    }

    private static Map<Generators, List<ServiceConfig>> parseUnquotedObjectKeyConfigFileMap(String json) throws JsonProcessingException {
        Map<Generators, List<ServiceConfig>> result = new LinkedHashMap<>();
        int index = 1;
        int length = json.length() - 1;
        while (index < length) {
            while (index < length && (Character.isWhitespace(json.charAt(index)) || json.charAt(index) == ',')) {
                index++;
            }
            if (index >= length) {
                break;
            }
            if (json.charAt(index) != '{') {
                throw new BusinessException("配置文件 JSON 键格式无效");
            }
            int keyEnd = scanBalanced(json, index, '{', '}');
            String keyJson = json.substring(index, keyEnd + 1);
            index = keyEnd + 1;
            while (index < length && Character.isWhitespace(json.charAt(index))) {
                index++;
            }
            if (index >= length || json.charAt(index) != ':') {
                throw new BusinessException("配置文件 JSON 缺少分隔符 ':'");
            }
            index++;
            while (index < length && Character.isWhitespace(json.charAt(index))) {
                index++;
            }
            if (index >= length || json.charAt(index) != '[') {
                throw new BusinessException("配置文件 JSON 值必须为数组");
            }
            int valEnd = scanBalanced(json, index, '[', ']');
            String valJson = json.substring(index, valEnd + 1);
            index = valEnd + 1;

            Generators generator = MAPPER.readValue(keyJson, Generators.class);
            List<ServiceConfig> configs = MAPPER.readValue(valJson, new TypeReference<>() {
            });
            result.put(generator, configs == null ? List.of() : configs);
        }
        return result;
    }

    private static int scanBalanced(String json, int start, char open, char close) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
                continue;
            }
            if (ch == '"') {
                inString = true;
            } else if (ch == open) {
                depth++;
            } else if (ch == close) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        throw new BusinessException("配置文件 JSON 括号未闭合");
    }

    public static String serializeConfigFileMap(Map<Generators, List<ServiceConfig>> configFileMap) {
        List<Map<String, Object>> entries = new ArrayList<>();
        if (configFileMap != null) {
            configFileMap.forEach((generator, configs) -> {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("generator", generator);
                entry.put("configs", configs);
                entries.add(entry);
            });
        }
        return toJson(entries);
    }
}
