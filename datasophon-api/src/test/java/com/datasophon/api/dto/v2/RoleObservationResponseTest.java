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

package com.datasophon.api.dto.v2;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class RoleObservationResponseTest {

    private static final Date LAST_TIME = Date.from(Instant.parse("2026-12-27T02:00:00Z"));
    private final ObjectMapper mapper = new ObjectMapper()
            .setDateFormat(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss"))
            .setTimeZone(TimeZone.getTimeZone("GMT+8"));
    private final ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();

    private List<JsonNode> responses() {
        role.setId(41);
        role.setCreateTime(new Date(0));
        return List.of(mapper.valueToTree(ServiceRoleInstanceResponse.from(role)),
                mapper.valueToTree(HostRoleResponse.from(role)));
    }

    @Test
    void unobservedRoleHasNoProbeOrInventedTime() {
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        for (JsonNode json : responses()) {
            assertThat(json.path("serviceRoleStateCode").intValue()).isEqualTo(1);
            assertThat(json.path("serviceRoleState").textValue()).isEqualTo("RUNNING");
            for (String key : List.of("lastProbeStatus", "probeValid", "lastProbeReason", "lastReliableTime", "observationSeq")) {
                assertThat(json.path(key)).as(key).isEqualTo(mapper.nullNode());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"WORKER_NOT_REGISTERED", "WORKER_OVERLOADED"})
    void firstUnknownKeepsReasonWithoutUsingCreationTime(String reason) {
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        observe(ProbeOutcome.UNKNOWN, reason, 1L, null);
        assertResponses("RUNNING", 1, "UNKNOWN", false, reason, 1L, null);
    }

    @Test
    void lossAndRecoveryKeepRegistrationSeparateFromProbeTime() {
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        observe(ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 1L, LAST_TIME);
        assertResponses("RUNNING", 1, "RUNNING", true, "NO_CONTRACT_EXIT_ZERO", 1L, "2026-12-27 10:00:00");
        observe(ProbeOutcome.UNKNOWN, "TRANSPORT_UNAVAILABLE", 2L, LAST_TIME);
        assertResponses("RUNNING", 1, "UNKNOWN", false, "TRANSPORT_UNAVAILABLE", 2L, "2026-12-27 10:00:00");

        // A stop command may change registration without changing the time of the successful RUNNING probe.
        role.setServiceRoleState(ServiceRoleState.STOP);
        assertResponses("STOP", 2, "UNKNOWN", false, "TRANSPORT_UNAVAILABLE", 2L, "2026-12-27 10:00:00");
        Date stopped = Date.from(Instant.parse("2026-12-27T02:10:00Z"));
        observe(ProbeOutcome.STOPPED, "NO_CONTRACT_EXIT_NONZERO", 3L, stopped);
        assertResponses("STOP", 2, "STOPPED", true, "NO_CONTRACT_EXIT_NONZERO", 3L, "2026-12-27 10:10:00");
        observe(ProbeOutcome.UNKNOWN, "TRANSPORT_DEADLINE_EXCEEDED", 4L, stopped);
        assertResponses("STOP", 2, "UNKNOWN", false, "TRANSPORT_DEADLINE_EXCEEDED", 4L, "2026-12-27 10:10:00");

        role.setServiceRoleState(ServiceRoleState.RUNNING);
        observe(ProbeOutcome.RUNNING, "OTELCOLLECTOR_0_157_0_STATUS", 5L, Date.from(Instant.parse("2026-12-27T02:20:00Z")));
        assertResponses("RUNNING", 1, "RUNNING", true, "OTELCOLLECTOR_0_157_0_STATUS", 5L, "2026-12-27 10:20:00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "FUTURE_CODE", "TRANSPORT_UNLISTED", "TRANSPORT_UNAVAILABLE /tmp/role",
            "WORKER_OVERLOADED detail", "sh /opt/example/status", "PROCESS_TIMEOUT\n at example.Status.run(Status.java:1)"})
    void rawReasonsNeverReachEitherResponse(String raw) {
        role.setServiceRoleState(ServiceRoleState.DECOMMISSIONING);
        observe(ProbeOutcome.UNKNOWN, raw, 7L, LAST_TIME);
        assertResponses("DECOMMISSIONING", 4, "UNKNOWN", false, "UNKNOWN_REASON", 7L, "2026-12-27 10:00:00");
        assertThat(role.getLastProbeReason()).isEqualTo(raw);
    }

    private void observe(ProbeOutcome status, String reason, long seq, Date time) {
        role.setLastProbeStatus(status);
        role.setLastProbeReason(reason);
        role.setObservationSeq(seq);
        role.setLastReliableTime(time);
    }

    private void assertResponses(String state, int code, String status, boolean valid, String reason, long seq, String time) {
        for (JsonNode json : responses()) {
            assertThat(json.path("id").intValue()).isEqualTo(41);
            assertThat(json.path("serviceRoleState").textValue()).isEqualTo(state);
            assertThat(json.path("serviceRoleStateCode").intValue()).isEqualTo(code);
            assertThat(json.path("lastProbeStatus").textValue()).isEqualTo(status);
            assertThat(json.path("probeValid")).isEqualTo(mapper.getNodeFactory().booleanNode(valid));
            assertThat(json.path("lastProbeReason").textValue()).isEqualTo(reason);
            assertThat(json.path("observationSeq")).isEqualTo(mapper.getNodeFactory().numberNode(seq));
            assertThat(json.path("lastReliableTime")).isEqualTo(time == null ? mapper.nullNode() : mapper.getNodeFactory().textNode(time));
        }
    }
}
