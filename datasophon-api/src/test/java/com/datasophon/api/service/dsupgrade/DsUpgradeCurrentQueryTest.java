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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterArchType;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DsUpgradeCurrentQueryTest {
    private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
    private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    private final ClusterInfoService clusters = mock(ClusterInfoService.class);
    private final DsUpgradeService service = new DsUpgradeService(attempts, instances,
            mock(ClusterServiceRoleInstanceService.class), clusters, mock(FrameServiceService.class),
            mock(FrameServiceRoleService.class), mock(ClusterHostService.class), mock(WorkerCallAdapter.class),
            mock(ClusterServiceRoleInstanceWebuisService.class));
    private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
    private final ClusterInfoEntity cluster = new ClusterInfoEntity();

    @BeforeEach
    void setUp() {
        instance.setId(17);
        instance.setClusterId(5);
        instance.setServiceName("DS");
        cluster.setId(5);
        cluster.setArchType(ClusterArchType.physical);
        when(instances.getById(17)).thenReturn(instance);
        when(clusters.getById(5)).thenReturn(cluster);
    }

    @Test
    void returnsNullWhenValidDsInstanceHasNoUpgradeRecord() {
        assertThat(service.current(5, 17)).isNull();
        verify(attempts).findCurrentByInstance(5, 17);
        verifyNoMoreInteractions(attempts);
    }

    @Test
    void returnsAcceptanceDetailsWithoutChangingVersionOrState() {
        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId("upgrade-17");
        attempt.setClusterId(5);
        attempt.setServiceInstanceId(17);
        attempt.setPhase("SUCCEEDED");
        attempt.setOperationKind("UPGRADE");
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setObservedSchemaVersion("3.4.3");
        attempt.setAcceptedBy("cluster-manager");
        attempt.setAcceptedTime(new java.util.Date(123456));
        when(attempts.findCurrentByInstance(5, 17)).thenReturn(attempt);

        var result = service.current(5, 17);

        assertThat(result.getUpgradeId()).isEqualTo("upgrade-17");
        assertThat(result.getPhase()).isEqualTo("SUCCEEDED");
        assertThat(result.getSourceProgramVersion()).isEqualTo("3.4.1");
        assertThat(result.getTargetProgramVersion()).isEqualTo("3.4.3");
        assertThat(result.getObservedSchemaVersion()).isEqualTo("3.4.3");
        assertThat(result.getAcceptedBy()).isEqualTo("cluster-manager");
        assertThat(result.getAcceptedTime()).isEqualTo(attempt.getAcceptedTime());
        verify(attempts).findCurrentByInstance(5, 17);
        verifyNoMoreInteractions(attempts);
        verify(instances, never()).updateById(any(ClusterServiceInstanceEntity.class));
    }

    @Test
    void rejectsWrongClusterMissingInstanceAndNonDsBeforeQueryingHistory() {
        assertThatThrownBy(() -> service.current(6, 17)).isInstanceOf(BusinessException.class);
        when(instances.getById(17)).thenReturn(null);
        assertThatThrownBy(() -> service.current(5, 17)).isInstanceOf(BusinessException.class);
        when(instances.getById(17)).thenReturn(instance);
        instance.setServiceName("HIVE");
        assertThatThrownBy(() -> service.current(5, 17)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(attempts);
    }

    @Test
    void rejectsK8sAndMissingClusterBeforeQueryingHistory() {
        cluster.setArchType(ClusterArchType.k8s);
        assertThatThrownBy(() -> service.current(5, 17)).isInstanceOf(BusinessException.class);
        when(clusters.getById(5)).thenReturn(null);
        assertThatThrownBy(() -> service.current(5, 17)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(attempts);
    }
}
