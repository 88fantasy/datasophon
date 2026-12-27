package com.datasophon.common.jackson;

import com.datasophon.common.model.Generators;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;

/** Keep the existing upgrade payload format for configuration maps nested in service roles. */
public final class GeneratorKeyModule extends SimpleModule {

    private static final ObjectMapper KEY_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public GeneratorKeyModule() {
        addKeySerializer(Generators.class, new JsonSerializer<>() {
            @Override
            public void serialize(Generators value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                gen.writeFieldName(KEY_MAPPER.writeValueAsString(value));
            }
        });
        addKeyDeserializer(Generators.class, new KeyDeserializer() {
            @Override
            public Object deserializeKey(String key, DeserializationContext ctxt) throws IOException {
                if (key == null || key.isBlank()) {
                    return null;
                }
                return KEY_MAPPER.readValue(key, Generators.class);
            }
        });
    }
}
