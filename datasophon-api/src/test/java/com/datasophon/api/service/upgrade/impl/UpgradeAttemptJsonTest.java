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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse.NodeProgress;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.service.upgrade.impl.UpgradeOperationEvent.StoredEvent;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class UpgradeAttemptJsonTest {

    @Test
    void appendingPreservesLegacyNamesNullsUnknownFieldsAndOriginalScalarTypes() {
        var attempt = new ServiceUpgradeAttemptEntity();
        String legacy = """
                [{"op":"OLD","date":"2025-03-08","result":null,"extension":[true,{"future":42}]},
                 {"operation":"PREPARE_NODE","recordedAt":123,"roleName":null},null,{}]
                """;
        attempt.setOperationHistoryJson(legacy);
        var history = StoredEvent.read(attempt);
        var event = UpgradeOperationEvent.operation("STOP", "n1", null, "STOPPED", null);
        var saved = UpgradeJson.parseObjectList(UpgradeOperationEvent.append(history, event));
        assertThat(saved.subList(0, history.size())).isEqualTo(UpgradeJson.parseObjectList(legacy));
        assertThat(saved.getLast()).containsOnlyKeys("operation", "hostname", "roleName", "result", "recordedAt")
                .containsEntry("roleName", null).containsEntry("recordedAt", event.recordedAt().getTime());
        assertThat(UpgradeJson.toJson(StoredEvent.readLenient(attempt))).isEqualTo(UpgradeJson.toJson(history));
        attempt.setOperationHistoryJson("broken");
        assertThatThrownBy(() -> StoredEvent.read(attempt)).isInstanceOf(BusinessException.class);
        assertThat(StoredEvent.readLenient(attempt)).isEmpty();
    }

    @Test
    void fenceProofRejectsCoercedIdsFlagsAndNonStringHosts() {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("up");
        attempt.setClusterId(2);
        attempt.setServiceInstanceId(3);
        attempt.setNodePlanJson("{\"n1\":{\"oldPlan\":true}}");
        var ready = UpgradeOperationEvent.fence(attempt, "cmd", "COMMAND_FENCE_V1_READY", Map.of("hosts", List.of("n1")));
        String json = UpgradeJson.toJson(List.of(ready));
        assertThat(UpgradeJson.parseObjectList(json).getFirst()).containsOnlyKeys("operation", "commandId", "upgradeId",
                "clusterId", "serviceInstanceId", "protocolVersion", "recordedAt", "hosts");
        attempt.setOperationHistoryJson(json);
        assertThat(ServiceUpgradeAttemptStoreImpl.commandFenceHosts(attempt, "cmd", StoredEvent.read(attempt))).containsExactly("n1");
        for (String invalid : List.of(json.replace("\"protocolVersion\":1", "\"protocolVersion\":\"1\""),
                json.replace("\"clusterId\":2", "\"clusterId\":2.0"), json.replace("\"n1\"", "1"))) {
            attempt.setOperationHistoryJson(invalid);
            assertThatThrownBy(() -> ServiceUpgradeAttemptStoreImpl.commandFenceHosts(attempt, "cmd", StoredEvent.read(attempt)))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("缺少派发前全部主机协议证明");
        }
        assertThat(UpgradeJson.fromJson("{\"beforeDispatch\":\"true\"}", StoredEvent.class).beforeDispatch()).isNull();
    }

    @Test
    void eventReceiptAndClosureRetainTheirDifferentKeySets() {
        var reply = ServiceUpgradeReply.newBuilder().setUpgradeId("up").setCommandId("cmd")
                .setTargetPackageSha256("digest").setResult(ServiceUpgradeResult.NODE_PREPARED)
                .setNodeStateJson("{}").setDetail("ok").build();
        var operation = UpgradeOperationEvent.operation("INSPECT_NODE", "n1", "master", "CHECKED", reply);
        var event = UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(operation));
        assertThat(event).containsOnlyKeys("operation", "hostname", "roleName", "result", "recordedAt", "commandId",
                "originalCommandId", "recoveryStage", "schemaVersion", "schemaFingerprint", "packageSha256", "nodeStateJson")
                .containsEntry("packageSha256", "digest").containsEntry("result", "CHECKED").containsEntry("schemaVersion", "");
        var receipt = UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(UpgradeOperationEvent.receipt(reply)));
        assertThat(receipt).containsOnlyKeys("upgradeId", "commandId", "originalCommandId", "recoveryStage", "result",
                "schemaVersion", "schemaFingerprint", "targetPackageSha256", "nodeStateJson", "message")
                .containsEntry("targetPackageSha256", "digest").containsEntry("result", "NODE_PREPARED").containsEntry("message", "ok");
        var closure = new UpgradeOperationEvent.Closure("CANCEL_PREPARED", "CANCELLED", "operator",
                new Date(123), "PREPARED", null, null, null, null);
        assertThat(UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(closure))).containsEntry("previousOperation", null)
                .containsEntry("previousResult", null).containsEntry("previousError", null).doesNotContainKey("error");
    }

    @Test
    void preparationAndInspectionKeepDistinctEventAndReceiptFields() {
        var at = new Date(123);
        var preparation = new UpgradeOperationEvent.Preparation("PREPARE_ADMISSION", "PREPARED", null, null, "OFFLINE", at);
        var receipt = new UpgradeOperationEvent.PreparationReceipt("PREPARE_ADMISSION", "PREPARED", at, null, null, null);
        assertThat(UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(preparation))).containsOnlyKeys(
                "operation", "result", "upgradeMode", "recordedAt").containsEntry("upgradeMode", "OFFLINE");
        assertThat(UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(receipt))).containsOnlyKeys(
                "operation", "result", "recordedAt").containsEntry("recordedAt", 123);
        var inspected = new UpgradeOperationEvent.Preparation("INSPECT_SCHEMA", "OK", "3.4.3", "", null, at);
        var inspection = new UpgradeOperationEvent.PreparationReceipt("INSPECT_SCHEMA", "OK", at, "3.4.3", "", "digest");
        assertThat(UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(inspected))).containsOnlyKeys(
                "operation", "result", "schemaVersion", "schemaFingerprint", "recordedAt").containsEntry("schemaFingerprint", "");
        assertThat(UpgradeJson.parseObjectOrEmpty(UpgradeJson.toJson(inspection))).containsOnlyKeys(
                "operation", "result", "schemaVersion", "schemaFingerprint", "recordedAt", "targetPackageSha256")
                .containsEntry("targetPackageSha256", "digest");
    }

    @Test
    void recoveryOfMissingEvidenceKeepsUnrelatedLegacyEntries() {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setOperationHistoryJson("""
                [{"operation":"PREPARE_NODE","hostname":"n1","result":"NODE_PREPARED",
                  "nodeStateJson":"{\\"sourceExisted\\":true}"},null,{"op":"legacy"}]
                """);
        var history = StoredEvent.read(attempt);
        var state = UpgradeNodeState.read(attempt);
        var event = UpgradeOperationEvent.operation("PREPARE_NODE", "n1", null, "NODE_PREPARED", null);
        state.record(event, null, history);
        assertThat(state.service("n1").matchesOriginal(Map.of("sourceExisted", true))).isTrue();
        assertThat(state.service("n1").operations()).containsEntry("originalStateRepairedFromHistory", true);
        assertThat(UpgradeJson.parseObjectList(UpgradeOperationEvent.append(history, event)).subList(0, 3))
                .isEqualTo(UpgradeJson.parseObjectList(attempt.getOperationHistoryJson()));
    }

    @Test
    void updatingOneRoleKeepsExplicitNullEvidenceAndStatusResponseOrdering() {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setNodeStateJson("""
                {"n1":{"_service":{"nodeOriginalState":null,"RESTORE_NODE":null,"future":42},
                       "worker":{"CONFIGURE":"CONFIGURED","old":{"value":null}}},"n2":null}
                """);
        var state = UpgradeNodeState.read(attempt);
        assertThat(state.service("n1").hasPrepareEvidence()).isTrue();
        assertThat(state.service("n1").restoreTouched()).isTrue();
        assertThat(state.service("n1").restored()).isFalse();
        assertThat(state.service("n2").hasPrepareEvidence()).isFalse();
        var event = UpgradeOperationEvent.operation("PREPARE_NODE", "n1", null, "NODE_PREPARED", null);
        var prior = new StoredEvent(Map.of("operation", "PREPARE_NODE", "hostname", "n1", "result", "NODE_PREPARED",
                "nodeStateJson", "{\"sourceExisted\":true}"));
        state.record(event, null, List.of(prior));
        attempt.setNodeStateJson(UpgradeJson.toJson(state));
        assertThat(attempt.getNodeStateJson()).isEqualTo("""
                {"n1":{"_service":{"nodeOriginalState":null,"RESTORE_NODE":null,"future":42,"PREPARE_NODE":"NODE_PREPARED"},\
                "worker":{"CONFIGURE":"CONFIGURED","old":{"value":null}}},"n2":null}""");
        assertThat(ServiceUpgradeStatusResponse.from(attempt).getNodeProgress()).containsExactly(
                new NodeProgress("n1", null, "PREPARE_NODE", "NODE_PREPARED"),
                new NodeProgress("n1", "worker", "CONFIGURE", "CONFIGURED"));
    }
}
