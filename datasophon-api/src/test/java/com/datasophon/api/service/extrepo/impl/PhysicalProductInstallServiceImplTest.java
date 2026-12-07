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

package com.datasophon.api.service.extrepo.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.RoleType;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class PhysicalProductInstallServiceImplTest {

    @Test
    void sortsRolesWithMissingSortNumberLast() {
        FrameServiceRoleEntity unranked = new FrameServiceRoleEntity()
                .setServiceRoleName("DorisFE");
        FrameServiceRoleEntity second = new FrameServiceRoleEntity()
                .setServiceRoleName("Second")
                .setSortNum(2);
        FrameServiceRoleEntity first = new FrameServiceRoleEntity()
                .setServiceRoleName("First")
                .setSortNum(1);
        List<FrameServiceRoleEntity> roles = new ArrayList<>(List.of(unranked, second, first));

        PhysicalProductInstallServiceImpl.sortServiceRoles(roles);

        assertThat(roles).extracting(FrameServiceRoleEntity::getServiceRoleName)
                .containsExactly("First", "Second", "DorisFE");
    }

    @Test
    void batchInstanceCommandsLockByAscendingId() {
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        ServiceUpgradeService upgrade = mock(ServiceUpgradeService.class);
        ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
        ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        PhysicalProductInstallServiceImpl install = new PhysicalProductInstallServiceImpl(
                mock(ServiceInstallService.class), instances, mock(FrameServiceRoleService.class),
                mock(ClusterServiceCommandHostService.class), hostCommands, commands, instances, roles,
                mock(ClusterHostService.class), mock(FrameServiceService.class), upgrade, mock(DAGExecutor.class));
        ClusterServiceInstanceEntity lower = instance(10);
        ClusterServiceInstanceEntity higher = instance(30);
        when(instances.getById(10)).thenReturn(lower);
        when(instances.getById(30)).thenReturn(higher);
        when(upgrade.lockInstanceForCommand(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setServiceRoleName("Worker");
        role.setHostname("host-1");
        role.setRoleType(RoleType.WORKER);
        when(roles.getServiceRoleInstanceListByServiceId(anyInt())).thenReturn(List.of(role));

        try {
            install.generateAndExecSrvInstCmd(1, CommandType.START_SERVICE, List.of(30, 10));
        } catch (RuntimeException ignored) {
            // 两次加锁之后才会访问未注入的集群服务。
        }

        InOrder order = inOrder(upgrade);
        order.verify(upgrade).lockInstanceForCommand(lower);
        order.verify(upgrade).lockInstanceForCommand(higher);
    }

    private static ClusterServiceInstanceEntity instance(int id) {
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(id);
        instance.setClusterId(1);
        instance.setServiceName("KAFKA");
        return instance;
    }
}
