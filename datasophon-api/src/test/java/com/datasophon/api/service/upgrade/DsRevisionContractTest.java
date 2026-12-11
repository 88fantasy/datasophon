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

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.grpc.api.DsNodeKind;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class DsRevisionContractTest {

    @Test
    void missingConfirmationRemainsUnconfirmedInJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ServiceUpgradePrepareRequest absent = mapper.readValue("{\"backupReference\":\"proof\"}", ServiceUpgradePrepareRequest.class);
        assertThat(absent.getBackupRecoverabilityConfirmed()).isNull();
        ServiceUpgradePrepareRequest denied = mapper.readValue("{\"backupRecoverabilityConfirmed\":false}", ServiceUpgradePrepareRequest.class);
        assertThat(denied.getBackupRecoverabilityConfirmed()).isFalse();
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
