package com.datasophon.worker.grpc;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.grpc.api.ServiceRoleRequest;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/** A single reconciled view for both command execution and the original receipt checks. */
final class RoleRequest<T> {

    private static final ObjectMapper JSON = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final ObjectReader PAYLOAD = JSON.readerForMapOf(Object.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final ServiceRoleRequest wire;
    private final T command;

    private RoleRequest(ServiceRoleRequest wire, T command) {
        this.wire = wire;
        this.command = command;
    }

    ServiceRoleRequest wire() {
        return wire;
    }

    T command() {
        return command;
    }

    // Never propagate parser diagnostics or caller-controlled keys to logs or replies.
    static final class Invalid extends Exception {
        private Invalid(String field) {
            super(field);
        }
    }

    static <T> RoleRequest<T> decode(ServiceRoleRequest request, Class<T> type) throws Invalid {
        ServiceRoleRequest wire;
        T command;
        try {
            wire = request.hasTypedRole() ? reconcile(request) : request;
            command = Objects.requireNonNull(JSON.readValue(wire.getJsonPayload(), type));
        } catch (IOException | RuntimeException malformed) {
            throw new Invalid("json_payload");
        }
        if (!wire.getConfigMapJson().isEmpty()) {
            try {
                if (command instanceof InstallServiceRoleCommand install) {
                    install.setCofigFileMap(ConfigFileEntry.toMap(files(wire)));
                } else if (command instanceof GenerateServiceConfigCommand config) {
                    config.setCofigFileMap(ConfigFileEntry.toMap(files(wire)));
                }
            } catch (IOException | RuntimeException malformed) {
                throw new Invalid("config_map_json");
            }
        }
        return new RoleRequest<>(wire, command);
    }

    private static List<ConfigFileEntry> files(ServiceRoleRequest wire) throws IOException {
        return JSON.readValue(wire.getConfigMapJson(), new TypeReference<>() {
        });
    }

    private static ServiceRoleRequest reconcile(ServiceRoleRequest request) throws IOException, Invalid {
        Map<String, Object> payload = request.getJsonPayload().isEmpty()
                ? new LinkedHashMap<>()
                : PAYLOAD.readValue(request.getJsonPayload());
        int originalSize = payload.size();
        for (var entry : request.getTypedRole().getAllFields().entrySet()) {
            var field = entry.getKey();
            String key = field.getJsonName();
            // An explicit JSON null differs from a missing key, including for defaulted booleans.
            if (payload.containsKey(key)) {
                if (!matches(key, payload.get(key), entry.getValue())) {
                    throw new Invalid(field.getName());
                }
            } else {
                payload.put(key, entry.getValue());
            }
        }
        var typed = request.getTypedRole();
        String service = name(payload, "serviceName", "service_name", request.getServiceName(), typed.getServiceName());
        String role = name(payload, "serviceRoleName", "service_role_name", request.getServiceRoleName(), typed.getServiceRoleName());
        if (originalSize == payload.size() && service.equals(request.getServiceName()) && role.equals(request.getServiceRoleName())) {
            return request;
        }
        // Only a typed-only or partially migrated sender needs the legacy digest input reconstructed.
        return request.toBuilder().setServiceName(service).setServiceRoleName(role)
                .setJsonPayload(JSON.writeValueAsString(payload)).build();
    }

    private static boolean matches(String key, Object legacy, Object typed) {
        if (legacy instanceof Integer value && typed instanceof Long number) {
            return number == value.longValue();
        }
        if ("serviceRoleType".equals(key) && legacy instanceof String value) {
            return value.equalsIgnoreCase((String) typed);
        }
        return typed.equals(legacy);
    }

    private static String name(Map<String, Object> payload, String key, String field, String envelope, String typed) throws Invalid {
        // Only an explicit typed name can stand in for a missing envelope in receipt checks.
        if (envelope.isEmpty()) {
            return typed;
        }
        if (payload.containsKey(key) && !envelope.equals(payload.get(key))) {
            throw new Invalid(field);
        }
        payload.put(key, envelope);
        return envelope;
    }
}
