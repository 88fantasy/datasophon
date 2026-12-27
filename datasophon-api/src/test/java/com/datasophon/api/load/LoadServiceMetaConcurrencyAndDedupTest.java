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

package com.datasophon.api.load;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.v2.AlertCategoryResponse;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.api.service.ddl.PhysicalDdlValidation;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LoadServiceMetaConcurrencyAndDedupTest {

    private final ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);

    private final FrameInfoService frameInfoService = mock(FrameInfoService.class);

    private final DdlMetaService ddlMetaService = mock(DdlMetaService.class);

    private ProbeLoadServiceMeta loadServiceMeta;

    @BeforeEach
    void setUp() {
        loadServiceMeta = new ProbeLoadServiceMeta();
        ReflectionTestUtils.setField(loadServiceMeta, "clusterInfoService", clusterInfoService);
        ReflectionTestUtils.setField(loadServiceMeta, "variableService", mock(ClusterVariableService.class));
        ReflectionTestUtils.setField(loadServiceMeta, "frameInfoService", frameInfoService);
        ReflectionTestUtils.setField(loadServiceMeta, "ddlMetaService", ddlMetaService);
        when(clusterInfoService.list()).thenReturn(List.of());
        when(frameInfoService.saveFrameIfAbsent(any())).thenReturn(new FrameInfoEntity());
    }

    @Test
    void blankVersionIsRecordedAndDoesNotBlockTheNextDefinition() throws Exception {
        MetaStorage storage = mock(MetaStorage.class);
        ServiceMetaItem blank = item("BIGDATA", "HDFS");
        ServiceMetaItem present = item("BIGDATA", "YARN");
        loadServiceMeta.storage = storage;
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(blank, present));
        when(storage.listService(MetaStorage.K8S)).thenReturn(List.of());
        when(storage.getServiceDdL(blank)).thenReturn("{\"name\":\"HDFS\",\"version\":\"  \"}");
        when(storage.getServiceDdL(present)).thenReturn(LoadServiceMetaReloadTest.ddl("YARN"));
        when(ddlMetaService.loadServicePhysicalDdl(anyList(), any(), argThat(c -> present.equals(c.item()))))
                .thenReturn(new FrameServiceEntity().setServiceName("YARN").setServiceVersion("1.0"));

        MetaReloadResult result = loadServiceMeta.reloadAllMeta();

        assertThat(result.getPhysicalTotal()).isEqualTo(2);
        assertThat(result.getPhysicalLoaded()).isEqualTo(1);
        assertThat(result.getErrors()).singleElement().asString().contains("HDFS").contains("version");
        verify(ddlMetaService).loadServicePhysicalDdl(anyList(), any(), argThat(c -> present.equals(c.item())));
        verify(ddlMetaService, never()).loadServicePhysicalDdl(anyList(), any(), argThat(c -> blank.equals(c.item())));
    }

    @Test
    void reloadAllMetaHoldsTheSecondCallerOutsideTheLoad() throws Exception {
        MetaStorage storage = mock(MetaStorage.class);
        ServiceMetaItem item = item("BIGDATA", "HDFS");
        loadServiceMeta.storage = storage;
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(item));
        when(storage.listService(MetaStorage.K8S)).thenReturn(List.of());
        when(storage.getServiceDdL(item)).thenReturn(LoadServiceMetaReloadTest.ddl("HDFS"));

        AtomicInteger entered = new AtomicInteger();
        AtomicInteger inside = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean(false);
        CountDownLatch firstInside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(ddlMetaService.loadServicePhysicalDdl(anyList(), any(), any(PhysicalDdlValidation.Candidate.class))).thenAnswer(invocation -> {
            int concurrent = inside.incrementAndGet();
            int visit = entered.incrementAndGet();
            try {
                if (concurrent > 1) {
                    overlapped.set(true);
                }
                if (visit == 1) {
                    firstInside.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("first reload was not released");
                    }
                }
                return new FrameServiceEntity().setServiceName("HDFS").setServiceVersion("1.0");
            } finally {
                inside.decrementAndGet();
            }
        });

        Thread first = new Thread(loadServiceMeta::reloadAllMeta, "reload-first");
        Thread second = new Thread(loadServiceMeta::reloadAllMeta, "reload-second");
        first.start();
        assertThat(firstInside.await(5, TimeUnit.SECONDS)).isTrue();
        second.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline && !overlapped.get()) {
            Thread.State state = second.getState();
            if (entered.get() == 1 && (state == Thread.State.WAITING || state == Thread.State.BLOCKED)) {
                break;
            }
            Thread.onSpinWait();
        }

        assertThat(overlapped).isFalse();
        assertThat(entered).hasValue(1);
        assertThat(second.getState()).isIn(Thread.State.WAITING, Thread.State.BLOCKED);
        release.countDown();
        first.join(5000);
        second.join(5000);
        assertThat(first.isAlive()).isFalse();
        assertThat(second.isAlive()).isFalse();
        assertThat(overlapped).isFalse();
        assertThat(entered).hasValue(2);
    }

    @Test
    void alertCategoriesSkipNullAndKeepTheFirstServiceName() {
        FrameServiceEntity hdfs = new FrameServiceEntity().setServiceName("HDFS");
        FrameServiceEntity yarn = new FrameServiceEntity().setServiceName("YARN");
        FrameServiceEntity hdfsAgain = new FrameServiceEntity().setServiceName("HDFS");

        assertThat(AlertCategoryResponse.fromList(null)).isEmpty();
        assertThat(AlertCategoryResponse.fromList(Arrays.asList(hdfs, null, yarn, hdfsAgain)))
                .extracting(AlertCategoryResponse::getServiceName)
                .containsExactly("HDFS", "YARN");
    }

    private static ServiceMetaItem item(String framework, String serviceName) {
        ServiceMetaItem item = new ServiceMetaItem();
        item.setFramework(framework);
        item.setServiceName(serviceName);
        return item;
    }

    private static final class ProbeLoadServiceMeta extends LoadServiceMeta {

        private MetaStorage storage;

        ProbeLoadServiceMeta() {
            super(new PhysicalDdlValidation("enforce"));
        }

        @Override
        MetaStorage openMetaStorage() {
            return storage;
        }
    }
}
