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

package com.datasophon.api.service.upgrade.impl;

import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ReconciliationSnapshot;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeReply;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.type.TypeReference;

/** Write only the fields belonging to this event. Existing entries can come from any Worker/Manager version. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.ALWAYS)
sealed interface UpgradeOperationEvent {

    String operation();

    static String append(List<? extends UpgradeOperationEvent> history, UpgradeOperationEvent addition) {
        List<UpgradeOperationEvent> events = new ArrayList<>(history.size() + 1);
        events.addAll(history);
        events.add(addition);
        return UpgradeJson.toJson(events);
    }

    /**
     * Retain the input object verbatim when appending, including absent vs explicit null and unknown fields.
     * Never coerce a string or decimal into an integer ID, protocol version or boolean proof.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    final class StoredEvent implements UpgradeOperationEvent {
        @JsonValue
        private final Map<String, Object> fields;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        StoredEvent(Map<String, Object> fields) {
            this.fields = Collections.unmodifiableMap(fields);
        }

        static List<StoredEvent> read(ServiceUpgradeAttemptEntity attempt) {
            return UpgradeJson.fromJson(attempt.getOperationHistoryJson(), new TypeReference<>() {
            });
        }

        static List<StoredEvent> readLenient(ServiceUpgradeAttemptEntity attempt) {
            return UpgradeJson.parseObjectList(attempt.getOperationHistoryJson()).stream()
                    .map(entry -> entry == null ? null : new StoredEvent(entry)).toList();
        }

        @Override
        public String operation() {
            return fields.get("operation") instanceof String value ? value : null;
        }

        String commandId() {
            return fields.get("commandId") instanceof String value ? value : null;
        }

        Boolean beforeDispatch() {
            return fields.get("beforeDispatch") instanceof Boolean value ? value : null;
        }

        List<?> hosts() {
            return fields.get("hosts") instanceof List<?> value ? value : null;
        }

        boolean hasRevocationChecks(Set<String> hosts) {
            if (!(fields.get("checks") instanceof List<?> checks)) {
                return false;
            }
            Set<String> revoked = new HashSet<>();
            for (Object check : checks) {
                if (check instanceof Map<?, ?> values && "REVOKE_COMMAND".equals(values.get("operation"))
                        && (!(values.get("hostname") instanceof String hostname)
                                || !Boolean.TRUE.equals(values.get("verified")) || !"RPC_CHAINS_EXITED".equals(values.get("result"))
                                || !revoked.add(hostname))) {
                    return false;
                }
            }
            return revoked.equals(hosts);
        }

        boolean matchesFence(ServiceUpgradeAttemptEntity attempt, String commandId, String operation) {
            return operation.equals(operation()) && Integer.valueOf(1).equals(fields.get("protocolVersion"))
                    && Objects.equals(fields.get("upgradeId"), attempt.getUpgradeId())
                    && Objects.equals(fields.get("commandId"), commandId)
                    && Objects.equals(fields.get("clusterId"), attempt.getClusterId())
                    && Objects.equals(fields.get("serviceInstanceId"), attempt.getServiceInstanceId());
        }

        boolean targetDispatch(String hostname) {
            String op = operation();
            return ("INSTALL_TARGET_ROLE".equals(op) || "CONFIGURE_TARGET_ROLE".equals(op) || "START_TARGET_ROLE".equals(op))
                    && (fields.get("hostname") == null || hostname.equals(fields.get("hostname")));
        }

        String preparedState(String hostname) {
            return Objects.equals(hostname, fields.get("hostname")) && "PREPARE_NODE".equals(operation())
                    && "NODE_PREPARED".equals(fields.get("result")) && fields.get("nodeStateJson") instanceof String json ? json : null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record CommandFence(String operation, String commandId, String upgradeId, Integer clusterId, Integer serviceInstanceId,
                        int protocolVersion, Date recordedAt, @JsonAnyGetter Map<String, ?> details) implements UpgradeOperationEvent {
    }

    static CommandFence fence(ServiceUpgradeAttemptEntity attempt, String commandId, String operation, Map<String, ?> details) {
        return new CommandFence(operation, commandId, attempt.getUpgradeId(), attempt.getClusterId(),
                attempt.getServiceInstanceId(), 1, new Date(), details);
    }

    static CommandFence preflight(ServiceUpgradeAttemptEntity attempt, String commandId, String hostname, String result,
                                  ServiceUpgradeReply reply) {
        var details = new LinkedHashMap<String, Object>();
        details.put("hostname", hostname);
        details.put("result", result);
        if (reply != null) {
            details.put("schemaFingerprint", reply.getSchemaFingerprint());
        }
        return fence(attempt, commandId, "INSTALL_SCHEMA_PREFLIGHT", details);
    }

    static CommandFence reconciled(ReconciliationSnapshot snapshot, String operator, Object checks) {
        var details = new LinkedHashMap<String, Object>();
        details.put("beforeDispatch", snapshot.beforeDispatch());
        details.put("operator", operator);
        details.put("checks", checks);
        details.put("previousPhase", snapshot.attempt().getPhase());
        return fence(snapshot.attempt(), snapshot.commandId(), "RECONCILE_INTERRUPTED", details);
    }

    static CommandFence cleanup(ServiceUpgradeAttemptEntity attempt, String commandId, String operator, String reason) {
        var details = new LinkedHashMap<String, String>();
        details.put("operator", operator);
        details.put("reason", reason);
        return fence(attempt, commandId, "CONFIRM_FAILED_INSTALL_CLEANUP", details);
    }

    static CommandFence dispatchFailure(ServiceUpgradeAttemptEntity attempt, String commandId, String error, boolean operatorStop) {
        var details = new LinkedHashMap<String, Object>();
        details.put("beforeDispatch", true);
        details.put("previousPhase", attempt.getPhase());
        if (!operatorStop) {
            details.put("operator", "SYSTEM");
        }
        details.put("error", error);
        return fence(attempt, commandId, operatorStop ? "OPERATOR_STOP_FAILED" : "RECONCILE_INTERRUPTED", details);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Operation(@JsonInclude(JsonInclude.Include.ALWAYS) String operation,
                     @JsonInclude(JsonInclude.Include.ALWAYS) String hostname,
                     @JsonInclude(JsonInclude.Include.ALWAYS) String roleName,
                     @JsonInclude(JsonInclude.Include.ALWAYS) String result, Date recordedAt,
                     String commandId, String originalCommandId, String recoveryStage, String schemaVersion,
                     String schemaFingerprint, String packageSha256, String nodeStateJson) implements UpgradeOperationEvent {
    }

    static Operation operation(String operation, String hostname, String roleName, String result, ServiceUpgradeReply reply) {
        return reply == null
                ? new Operation(operation, hostname, roleName, result, new Date(), null, null, null, null, null, null, null)
                : new Operation(operation, hostname, roleName, result, new Date(), reply.getCommandId(),
                        reply.getOriginalCommandId(), reply.getRecoveryStage().name(), reply.getSchemaVersion(),
                        reply.getSchemaFingerprint(), reply.getTargetPackageSha256(), reply.getNodeStateJson());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Receipt(String upgradeId, String commandId, String originalCommandId, String recoveryStage,
                   String result, String schemaVersion, String schemaFingerprint, String targetPackageSha256,
                   String nodeStateJson, String message) {
    }

    static Receipt receipt(ServiceUpgradeReply reply) {
        return new Receipt(reply.getUpgradeId(), reply.getCommandId(), reply.getOriginalCommandId(),
                reply.getRecoveryStage().name(), reply.getResult().name(), reply.getSchemaVersion(),
                reply.getSchemaFingerprint(), reply.getTargetPackageSha256(), reply.getNodeStateJson(), reply.getDetail());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Preparation(String operation, String result, String schemaVersion, String schemaFingerprint,
                       String upgradeMode, Date recordedAt) implements UpgradeOperationEvent {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PreparationReceipt(String operation, String result, Date recordedAt, String schemaVersion,
                              String schemaFingerprint, String targetPackageSha256) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record RecoveryAllocated(String operation, String commandId, String originalCommandId, Date recordedAt)
            implements UpgradeOperationEvent {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Resumed(String operation, String result, Date recordedAt) implements UpgradeOperationEvent {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Closure(String operation, String result, String operator, Date recordedAt, String previousPhase,
                   String previousOperation, String previousResult, String previousError,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String error) implements UpgradeOperationEvent {
    }
}
