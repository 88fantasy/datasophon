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
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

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
        ServiceUpgradeRequest added = ServiceUpgradeRequest.newBuilder().setUpgradeId("attempt")
                .setNodeKind(ServiceNodeKind.ADDED).setTargetInstallDir("ds-new").build();
        ServiceUpgradeRequest decoded = ServiceUpgradeRequest.parseFrom(added.toByteArray());
        assertThat(decoded.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(decoded.getCurrentInstallDir()).isEmpty();
        ServiceUpgradeRequest old = ServiceUpgradeRequest.parseFrom(ServiceUpgradeRequest.newBuilder()
                .setCurrentInstallDir("ds-old").build().toByteArray());
        assertThat(old.getNodeKind()).isEqualTo(ServiceNodeKind.SERVICE_NODE_KIND_UNSPECIFIED);
        String state = "{\"sourceExisted\":false,\"stableLinkExisted\":false}";
        ServiceUpgradeReply receipt = ServiceUpgradeReply.newBuilder().setNodeKind(ServiceNodeKind.ADDED)
                .setNodeStateJson(state).build();
        assertThat(ServiceUpgradeReply.parseFrom(receipt.toByteArray()).getNodeStateJson()).isEqualTo(state);
    }
}
