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

package com.datasophon.api.grpc;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.grpc.api.ServiceRoleRequest;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** The digest and the RPC use one immutable wire snapshot, even if the caller later edits the maps. */
record ConfigurationCommand(Target target, ServiceRoleRequest request) {

    record Target(int clusterId, int serviceInstanceId, String service, String role, String hostname,
                  String hostCommandId, String upgradeId, String ownerCommandId, String digest) {
    }

    static ConfigurationCommand snapshot(ObjectMapper mapper, String hostname, GenerateServiceConfigCommand command) {
        DsCommandIdentity owner = command.getDsCommandIdentity();
        Integer instanceId = command.getServiceInstanceId();
        String upgradeId = command.getUpgradeId();
        if (owner != null) {
            if (!Objects.equals(command.getClusterId(), owner.clusterId())
                    || (instanceId != null && instanceId != owner.serviceInstanceId())
                    || (upgradeId != null && !upgradeId.equals(owner.upgradeId()))) {
                throw new IllegalArgumentException("Configuration target does not match its owner");
            }
            instanceId = owner.serviceInstanceId();
            upgradeId = owner.upgradeId();
        }
        if (command.getClusterId() == null || command.getClusterId() <= 0 || instanceId == null || instanceId <= 0
                || hostname == null || hostname.isBlank() || command.getServiceName() == null || command.getServiceName().isBlank()
                || command.getServiceRoleName() == null || command.getServiceRoleName().isBlank()
                || (command.getHostCommandId() != null && command.getHostCommandId().isBlank())) {
            throw new IllegalArgumentException("Missing configuration target");
        }
        try {
            ServiceRoleRequest request = ServiceRoleRequest.newBuilder()
                    .setServiceName(command.getServiceName()).setServiceRoleName(command.getServiceRoleName())
                    .setJsonPayload(mapper.writeValueAsString(command))
                    .setConfigMapJson(mapper.writeValueAsString(ConfigFileEntry.fromMap(command.getCofigFileMap())))
                    .build();
            Target target = new Target(command.getClusterId(), instanceId, request.getServiceName(), request.getServiceRoleName(),
                    hostname, command.getHostCommandId(), upgradeId, owner == null ? null : owner.commandId(), digest(request));
            return new ConfigurationCommand(target, request);
        } catch (IOException | NoSuchAlgorithmException e) {
            // Serialization errors can include the offending configuration value.
            throw new IllegalArgumentException("Cannot encode configuration");
        }
    }

    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    static String digest(ServiceRoleRequest request) throws IOException, NoSuchAlgorithmException {
        Map<String, Object> payload = CANONICAL.readValue(request.getJsonPayload(), new TypeReference<>() {});
        List<Map<String, Object>> files = CANONICAL.readValue(request.getConfigMapJson(), new TypeReference<>() {});
        files.sort(Comparator.comparing(file -> (String) ((Map<?, ?>) file.get("generators")).get("filename")));
        for (var file : files) {
            if (file.get("configs") instanceof List<?> configs) {
                // Preserve the relative order of duplicate keys and the order of arrays inside each value.
                configs.sort(Comparator.comparing(item -> Objects.toString(((Map<?, ?>) item).get("name"), ""))
                        .thenComparing(item -> Objects.toString(((Map<?, ?>) item).get("key"), "")));
            }
        }
        byte[] bytes = CANONICAL.writeValueAsBytes(List.of(payload, files));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Override
    public String toString() {
        return "ConfigurationCommand[" + target + "]";
    }
}
