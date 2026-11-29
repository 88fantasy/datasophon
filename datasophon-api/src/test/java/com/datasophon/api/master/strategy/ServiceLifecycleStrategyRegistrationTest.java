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

package com.datasophon.api.master.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.dsupgrade.DsUpgradeService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class ServiceLifecycleStrategyRegistrationTest {

    @Test
    void componentScanRegistersOneRealDsLifecycleStrategyThatSupportsDs() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.scan("com.datasophon.api.master.strategy");
            context.registerBean(DsUpgradeService.class, () -> mock(DsUpgradeService.class));
            context.registerBean(WorkerCallAdapter.class, () -> mock(WorkerCallAdapter.class));
            context.registerBean(ClusterServiceCommandHostCommandService.class,
                    () -> mock(ClusterServiceCommandHostCommandService.class));
            context.registerBean(ClusterServiceRoleInstanceService.class,
                    () -> mock(ClusterServiceRoleInstanceService.class));
            context.registerBean(ClusterServiceRoleGroupConfigService.class,
                    () -> mock(ClusterServiceRoleGroupConfigService.class));
            context.refresh();

            List<ServiceLifecycleStrategy> strategies = List.copyOf(
                    context.getBeansOfType(ServiceLifecycleStrategy.class).values());
            assertThat(strategies).singleElement().isInstanceOf(DsServiceLifecycleStrategy.class);
            ServiceNode node = new ServiceNode();
            node.setServiceName("DS");
            node.setCommandType(CommandType.START_SERVICE);
            assertThat(strategies.getFirst().supports(node)).isTrue();
        }
    }
}
