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

package com.datasophon.api.service.upgrade.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.sql.Connection;

import org.junit.jupiter.api.Test;

import com.alibaba.druid.pool.DruidDataSource;

class ServiceUpgradeAttemptStoreLockConnectionTest {

    @Test
    void lockSessionsDoNotConsumeBusinessPoolSlots() throws Exception {
        try (DruidDataSource pool = new DruidDataSource()) {
            pool.setUrl("jdbc:h2:mem:lock-connection-test;MODE=MySQL;DB_CLOSE_DELAY=-1");
            pool.setUsername("sa");
            pool.setPassword("");
            pool.setMaxActive(1);
            pool.setMaxWait(1000);
            ServiceUpgradeAttemptStoreImpl store = new ServiceUpgradeAttemptStoreImpl(
                    mock(ClusterServiceInstanceMapper.class), mock(ClusterServiceCommandMapper.class),
                    mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), pool);

            // 两个并发持锁会话 + 一次业务借连接：若锁会话走池，maxActive=1 时第二个会话或业务借用必然超时
            try (
                    Connection firstLock = store.openLockConnection();
                    Connection secondLock = store.openLockConnection();
                    Connection business = pool.getConnection()) {
                assertThat(firstLock.isValid(1)).isTrue();
                assertThat(secondLock.isValid(1)).isTrue();
                assertThat(business.isValid(1)).isTrue();
                assertThat(pool.getActiveCount()).isEqualTo(1);
            }
        }
    }
}
