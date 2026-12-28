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

package com.datasophon.api.master.service;

import com.datasophon.api.master.inspection.RoleInspection;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

/** Retains the scheduler entry point and the lazy Spring dependencies of the status runner. */
@Component
public class ServiceRoleStatusCheckService {

    private final RoleInspection inspection;

    public ServiceRoleStatusCheckService(
                                         @Lazy ServiceDefinitionResolver definitionResolver,
                                         @Lazy ClusterServiceInstanceService serviceInstanceService,
                                         @Lazy ServiceUpgradeAttemptStore upgradeAttemptStore,
                                         @Lazy WorkerCallAdapter workerCalls,
                                         ClusterServiceRoleInstanceMapper roles,
                                         @Lazy ClusterAlertHistoryService alertHistoryService,
                                         PlatformTransactionManager transactionManager) {
        this.inspection = new RoleInspection(definitionResolver, serviceInstanceService, upgradeAttemptStore, workerCalls,
                roles, alertHistoryService, transactionManager, LoggerFactory.getLogger(ServiceRoleStatusCheckService.class));
    }

    /** Returns the number of accepted observations, including UNKNOWN. */
    public int checkStatusRunner(ClusterServiceRoleInstanceEntity role) {
        return inspection.inspect(role);
    }
}
