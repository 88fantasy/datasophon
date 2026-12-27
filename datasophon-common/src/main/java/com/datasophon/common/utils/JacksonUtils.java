package com.datasophon.common.utils;

import com.datasophon.common.jackson.GeneratorKeyModule;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/** Shared Jackson configuration. Never change a mapper after publication. */
public final class JacksonUtils {

    private static final ObjectMapper MAPPER = builder().build();

    // Persisted configuration and installation markers depend on the exact output bytes.
    // Sort bean properties, retaining the insertion order of map entries.
    private static final ObjectMapper COMPACT = builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, MapperFeature.USE_STD_BEAN_NAMING)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .addModule(new SimpleModule().addDeserializer(Number.class, new UntypedNumberDeserializer()))
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();

    // Historical untyped values used Double for exponent notation and BigDecimal for decimals.
    // Emitting 1e3 as an integer would make it pass integer-only checks after a round trip.
    private static final class UntypedNumberDeserializer extends JsonDeserializer<Number> {
        @Override
        public Number deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_FLOAT)) {
                return parser.getNumberValue();
            }
            String literal = parser.getText();
            BigDecimal decimal = parser.getDecimalValue();
            if (literal.indexOf('e') >= 0 || literal.indexOf('E') >= 0) {
                double value = decimal.doubleValue();
                if (Double.isFinite(value) && BigDecimal.valueOf(value).compareTo(decimal) == 0) {
                    return value;
                }
            }
            return decimal;
        }
    }

    private JacksonUtils() {
    }

    private static JsonMapper.Builder builder() {
        return JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .addModule(new GeneratorKeyModule())
                .defaultLocale(Locale.CHINA)
                .defaultTimeZone(TimeZone.getTimeZone("GMT+8"))
                .withConfigOverride(Date.class, config -> config.setFormat(JsonFormat.Value.forPattern("yyyy-MM-dd")))
                .disable(MapperFeature.DEFAULT_VIEW_INCLUSION)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS, SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    }

    /** Use readerFor()/writerFor() for per-call options. */
    public static ObjectMapper getInstance() {
        return MAPPER;
    }

    public static <T> T read(String json, Class<T> type) {
        return read(json, COMPACT.readerFor(type));
    }

    public static <T> T read(String json, TypeReference<T> type) {
        return read(json, COMPACT.readerFor(type));
    }

    public static Map<String, Object> readMap(String json) {
        return read(json, COMPACT.readerForMapOf(Object.class));
    }

    public static <T> List<T> readList(String json, Class<T> elementType) {
        return read(json, COMPACT.readerForListOf(elementType));
    }

    private static <T> T read(String json, ObjectReader reader) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return reader.readValue(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON for " + reader.getValueType(), e);
        }
    }

    public static String write(Object value) {
        return write(value, COMPACT.writer());
    }

    public static String pretty(Object value) {
        return write(value, COMPACT.writerWithDefaultPrettyPrinter());
    }

    private static String write(Object value, ObjectWriter writer) {
        try {
            return writer.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot serialize JSON", e);
        }
    }
}
