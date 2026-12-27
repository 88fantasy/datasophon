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
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.grpc.api.ServiceRoleRequest;

import java.io.IOException;
import java.util.Objects;

import com.fasterxml.jackson.databind.ObjectMapper;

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
        } catch (IOException e) {
            // Serialization errors can include the offending configuration value.
            throw new IllegalArgumentException("Cannot encode configuration");
        }
    }

    static String digest(ServiceRoleRequest request) throws IOException {
        return ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson());
    }

    @Override
    public String toString() {
        return "ConfigurationCommand[" + target + "]";
    }
}
