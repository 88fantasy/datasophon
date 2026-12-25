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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.service.upgrade.impl.UpgradeOperationEvent.StoredEvent;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

/** Host, role and operation names are dynamic keys. Only the affected role is updated. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.ALWAYS)
record UpgradeNodeState(@JsonValue Map<String, Object> hosts) {

    private static final String SERVICE = "_service";
    private static final String ORIGINAL = "nodeOriginalState";

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    UpgradeNodeState {
    }

    static UpgradeNodeState read(ServiceUpgradeAttemptEntity attempt) {
        return new UpgradeNodeState(UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson()));
    }

    boolean isEmpty() {
        return hosts.isEmpty();
    }

    RoleState service(String hostname) {
        return new RoleState(object(object(hosts.get(hostname)).get(SERVICE)));
    }

    void reconcile(String hostname, ServiceUpgradeReply reply) {
        // Reconciliation may populate missing entries, but must not replace malformed historical evidence.
        var host = object(hosts.computeIfAbsent(hostname, ignored -> new LinkedHashMap<>()));
        var state = object(host.computeIfAbsent(SERVICE, ignored -> new LinkedHashMap<>()));
        if (reply.getResult() == ServiceUpgradeResult.NODE_PREPARED) {
            var original = UpgradeJson.parseObjectOrEmpty(reply.getNodeStateJson());
            saveOriginal(state, original, "节点原状与已保存证据冲突");
            state.put("PREPARE_NODE", "NODE_PREPARED");
        } else if (reply.getResult() == ServiceUpgradeResult.NODE_UNTOUCHED) {
            state.put("PREPARE_NODE", "REJECTED_UNTOUCHED");
        }
    }

    void record(UpgradeOperationEvent.Operation event, ServiceUpgradeReply reply, List<StoredEvent> history) {
        String hostname = event.hostname();
        String role = event.roleName() == null ? SERVICE : event.roleName();
        var host = object(hosts.get(hostname));
        hosts.put(hostname, host);
        var state = object(host.get(role));
        host.put(role, state);
        state.put(event.operation(), event.result());

        boolean preparing = ServiceUpgradeOperation.PREPARE_NODE.name().equals(event.operation());
        if (reply != null) {
            if (preparing || reply.getResult() == ServiceUpgradeResult.NODE_PREPARED) {
                var original = UpgradeJson.parseObjectOrEmpty(reply.getNodeStateJson());
                if (!original.isEmpty()) {
                    saveOriginal(state, original, "节点原状记录与已存快照冲突: " + hostname);
                }
            }
        } else if (preparing && "NODE_PREPARED".equals(event.result()) && !state.containsKey(ORIGINAL)) {
            for (var previous : history.reversed()) {
                String raw = previous == null ? null : previous.preparedState(hostname);
                if (StringUtils.isNotBlank(raw)) {
                    var original = UpgradeJson.parseObjectOrEmpty(raw);
                    if (!original.isEmpty()) {
                        state.put(ORIGINAL, original);
                        state.put("originalStateRepairedFromHistory", true);
                    }
                    return;
                }
            }
        }
    }

    private static void saveOriginal(Map<String, Object> state, Map<String, Object> original, String conflict) {
        Object existing = state.putIfAbsent(ORIGINAL, original);
        if (existing != null && !Objects.equals(existing, original)) {
            throw new BusinessException(conflict);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.ALWAYS)
    record RoleState(@JsonValue Map<String, Object> operations) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        RoleState {
        }

        boolean matchesOriginal(Map<String, Object> observed) {
            return observed.equals(operations.get(ORIGINAL));
        }

        boolean restored() {
            return "NODE_RESTORED".equals(operations.get("RESTORE_NODE"));
        }

        boolean restoreTouched() {
            return operations.containsKey("RESTORE_NODE");
        }

        boolean hasPrepareEvidence() {
            Object prepare = operations.get("PREPARE_NODE");
            return operations.containsKey(ORIGINAL) || prepare != null && !"NODE_UNTOUCHED".equals(prepare)
                    && !"REJECTED_UNTOUCHED".equals(prepare);
        }
    }
}
