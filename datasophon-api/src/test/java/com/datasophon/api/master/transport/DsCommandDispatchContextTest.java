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

package com.datasophon.api.master.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeRequest;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DsCommandDispatchContextTest {
    private final DsCommandIdentity identity = new DsCommandIdentity(5, 17, "upgrade", "command");

    @Test
    void adapterTagsAllRoleMutationsEvenWhenSourceStopHasNoDirectoryOwnership() {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
        InstallServiceRoleCommand install = new InstallServiceRoleCommand();
        install.setClusterId(5);
        install.setServiceName("DS");
        GenerateServiceConfigCommand config = new GenerateServiceConfigCommand();
        config.setClusterId(5);
        config.setServiceName("DS");
        ServiceRoleOperateCommand role = role();
        DsCommandDispatchContext.run(identity, () -> {
            adapter.installServiceRole("host", install);
            adapter.configureServiceRole("host", config);
            adapter.startServiceRole("host", role);
            adapter.stopServiceRole("host", role);
            adapter.restartServiceRole("host", role);
        });
        assertThat(install.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(config.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(role.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(role.getUpgradeId()).isNull();
        verify(client).stopServiceRole("host", role);
        adapter.startServiceRole("host", role);
        assertThat(role.getDsCommandIdentity()).isNull();
    }

    @Test
    void adapterTagsOnlyMatchingSchemaAndNodeMutations() {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
        for (DsUpgradeOperation operation : List.of(DsUpgradeOperation.INITIALIZE_SCHEMA, DsUpgradeOperation.MIGRATE_SCHEMA,
                DsUpgradeOperation.PREPARE_NODE, DsUpgradeOperation.RESTORE_NODE)) {
            DsUpgradeRequest request = request(operation);
            DsCommandDispatchContext.run(identity, () -> adapter.executeDsUpgrade("host", request, 60));
        }
        ArgumentCaptor<DsUpgradeRequest> request = ArgumentCaptor.forClass(DsUpgradeRequest.class);
        verify(client, org.mockito.Mockito.times(4)).executeDsUpgrade(eq("host"), request.capture(), anyLong());
        assertThat(request.getAllValues()).allSatisfy(value -> assertThat(value.getCommandId()).isEqualTo("command"));
        DsUpgradeRequest inspect = request(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        DsCommandDispatchContext.run(identity, () -> assertThat(DsCommandDispatchContext.attach(inspect).getCommandId()).isEmpty());
        DsCommandDispatchContext.run(identity, () -> assertThatThrownBy(() -> DsCommandDispatchContext.attach(
                request(DsUpgradeOperation.MIGRATE_SCHEMA).toBuilder().setServiceInstanceId(18).build()))
                .hasMessageContaining("does not match"));
    }

    @Test
    void contextIsRestoredAfterFailureAndNestedExecution() {
        DsCommandIdentity inner = new DsCommandIdentity(5, 17, "upgrade", "another-command");
        DsCommandDispatchContext.run(identity, () -> {
            assertThatThrownBy(() -> DsCommandDispatchContext.run(inner, () -> {
                throw new IllegalStateException("interrupted");
            }))
                    .hasMessage("interrupted");
            ServiceRoleOperateCommand role = role();
            DsCommandDispatchContext.attach(role);
            assertThat(role.getDsCommandIdentity()).isEqualTo(identity);
        });
        ServiceRoleOperateCommand next = role();
        DsCommandDispatchContext.attach(next);
        assertThat(next.getDsCommandIdentity()).isNull();
    }

    private static ServiceRoleOperateCommand role() {
        ServiceRoleOperateCommand role = new ServiceRoleOperateCommand();
        role.setServiceName("DS");
        role.setClusterId(5);
        return role;
    }

    private static DsUpgradeRequest request(DsUpgradeOperation operation) {
        return DsUpgradeRequest.newBuilder().setOperation(operation).setClusterId(5).setServiceInstanceId(17).setUpgradeId("upgrade").build();
    }
}
