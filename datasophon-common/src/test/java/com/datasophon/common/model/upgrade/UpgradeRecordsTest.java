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

package com.datasophon.common.model.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;

import java.util.List;

import org.junit.jupiter.api.Test;

class UpgradeRecordsTest {

    @Test
    void shouldRoundTripUpgradeRecordsWithJacksonAndIgnoreUnknownFields() throws Exception {
        var mapper = JacksonUtils.getInstance();

        NodePlanEntry plan = new NodePlanEntry(
                "EXISTING", "ds-3.4.1", "ds-3.4.3", "ds",
                List.of("MasterServer"), List.of("MasterServer"));
        NodePlanEntry planRead = mapper.readValue(mapper.writeValueAsString(plan), NodePlanEntry.class);
        assertEquals(plan, planRead);

        NodeOriginalState orig = mapper.readValue("""
                {
                  "nodeKind": "EXISTING",
                  "currentInstallDir": "ds-3.4.1",
                  "targetInstallDir": "ds-3.4.3",
                  "stableLink": "ds",
                  "sourceExisted": true,
                  "stableLinkExisted": true,
                  "originalLinkTarget": "/opt/datasophon/ds-3.4.1",
                  "targetWasAbsent": true,
                  "extraLegacyField": "ignored"
                }
                """, NodeOriginalState.class);
        assertEquals("EXISTING", orig.nodeKind());
        assertTrue(orig.sourceExisted());

        RoleSnapshotPayload snapshot = new RoleSnapshotPayload(
                List.of(new RoleSnapshotPayload.RoleSnapshotItem(1, 2, "MasterServer", "ddh-01", "MASTER", "ds-3.4.1")),
                List.of(new RoleSnapshotPayload.RoleSnapshotItem(null, null, "MasterServer", "ddh-01", "MASTER", "ds-3.4.3")));
        RoleSnapshotPayload snapshotRead = mapper.readValue(mapper.writeValueAsString(snapshot), RoleSnapshotPayload.class);
        assertEquals(snapshot, snapshotRead);

        TargetRoleMetadataReceipt receipt = new TargetRoleMetadataReceipt(10, 29, "WorkerServer", "ddh-05", 99);
        TargetRoleMetadataReceipt receiptRead = mapper.readValue(mapper.writeValueAsString(receipt), TargetRoleMetadataReceipt.class);
        assertEquals(receipt, receiptRead);
    }
}
