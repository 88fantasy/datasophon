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

package com.datasophon.api.service.dsupgrade;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.api.dto.dsupgrade.DsUpgradePrepareRequest;
import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsNodeKind;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;

import java.util.Date;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class DsRevisionContractTest {

    @Test
    void missingConfirmationRemainsUnconfirmedAcrossJsonAndStatusReadback() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        DsUpgradePrepareRequest absent = mapper.readValue("{\"backupReference\":\"proof\"}", DsUpgradePrepareRequest.class);
        assertThat(absent.getBackupRecoverabilityConfirmed()).isNull();
        DsUpgradePrepareRequest denied = mapper.readValue("{\"backupRecoverabilityConfirmed\":false}", DsUpgradePrepareRequest.class);
        assertThat(denied.getBackupRecoverabilityConfirmed()).isFalse();
        DsUpgradeAttemptEntity legacy = new DsUpgradeAttemptEntity();
        legacy.setBackupReference("legacy-proof");
        assertThat(DsUpgradeStatusResponse.from(legacy).getBackupRecoverabilityConfirmed()).isNull();
        Date confirmedAt = new Date(123456789L);
        legacy.setBackupRecoverabilityConfirmed(true);
        legacy.setBackupConfirmedBy("authenticated-operator");
        legacy.setBackupConfirmedTime(confirmedAt);
        DsUpgradeStatusResponse response = DsUpgradeStatusResponse.from(legacy);
        assertThat(response.getBackupRecoverabilityConfirmed()).isTrue();
        assertThat(response.getBackupConfirmedBy()).isEqualTo("authenticated-operator");
        assertThat(response.getBackupConfirmedTime()).isEqualTo(confirmedAt);
    }

    @Test
    void addedNodeAndOriginalStateSurviveWireRoundTripWithoutInventingOldDirectory() throws Exception {
        DsUpgradeRequest added = DsUpgradeRequest.newBuilder().setUpgradeId("attempt")
                .setNodeKind(DsNodeKind.ADDED).setTargetInstallDir("ds-new").build();
        DsUpgradeRequest decoded = DsUpgradeRequest.parseFrom(added.toByteArray());
        assertThat(decoded.getNodeKind()).isEqualTo(DsNodeKind.ADDED);
        assertThat(decoded.getCurrentInstallDir()).isEmpty();
        DsUpgradeRequest old = DsUpgradeRequest.parseFrom(DsUpgradeRequest.newBuilder()
                .setCurrentInstallDir("ds-old").build().toByteArray());
        assertThat(old.getNodeKind()).isEqualTo(DsNodeKind.DS_NODE_KIND_UNSPECIFIED);
        String state = "{\"sourceExisted\":false,\"stableLinkExisted\":false}";
        DsUpgradeReply receipt = DsUpgradeReply.newBuilder().setNodeKind(DsNodeKind.ADDED)
                .setNodeStateJson(state).build();
        assertThat(DsUpgradeReply.parseFrom(receipt.toByteArray()).getNodeStateJson()).isEqualTo(state);
    }
}
