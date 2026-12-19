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

package com.datasophon.api.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.client.CommonNexusClient;
import com.datasophon.common.utils.nexus.client.RawRepoClient;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.io.FileNotFoundException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletResponse;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

/**
 * 覆盖 downloadTemplate 迁移后的三级回退：meta 存储命中 / 回退历史扁平路径 / 两者皆无返回 404。
 * 详见配置模板从 worker 迁移到元数据目录的实施计划第 4 阶段。
 */
class ServiceInstallServiceImplDownloadTemplateTest {

    private final FrameServiceService frameService = mock(FrameServiceService.class);

    private final ServiceInstallServiceImpl service = new ServiceInstallServiceImpl(
            mock(ClusterInfoService.class),
            mock(FrameInfoService.class),
            frameService,
            mock(FrameServiceRoleService.class),
            mock(ClusterServiceCommandService.class),
            mock(ClusterServiceInstanceService.class),
            mock(ClusterVariableService.class),
            mock(ClusterServiceInstanceRoleGroupService.class),
            mock(ClusterServiceRoleGroupConfigService.class),
            mock(ClusterServiceRoleInstanceService.class),
            mock(ServiceUpgradeMutationGuard.class));

    @Test
    void hitsMetaStorageAndSkipsFlatFallback() throws Exception {
        MetaStorage metaStorage = mock(MetaStorage.class);
        doAnswer(invocation -> {
            MetaStorage.OutputStreamSupplier supplier = invocation.getArgument(2);
            try (OutputStream out = supplier.get()) {
                out.write("meta-content".getBytes(StandardCharsets.UTF_8));
            }
            return null;
        }).when(metaStorage).downResource(any(), anyString(), any());

        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);

            MockHttpServletResponse response = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "APISIX", "apisix-config.ftl", response);

            assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("meta-content");
            assertThat(response.getStatus()).isEqualTo(200);
            verify(metaStorage).downResource(
                    argThat(item -> "datacluster-physical".equals(item.getFramework())
                            && "APISIX".equals(item.getServiceName())
                            && MetaStorage.PHYSICAL.equals(item.getType())),
                    eq("templates/apisix-config.ftl"),
                    any());
        }
    }

    @Test
    void selectsOnlyTheRequestedVersionEvenWhenFlatTemplateExists() throws Exception {
        MetaStorage storage = mock(MetaStorage.class);
        doAnswer(invocation -> {
            ServiceMetaItem item = invocation.getArgument(0);
            MetaStorage.OutputStreamSupplier out = invocation.getArgument(2);
            String path = item.getVersionPath();
            if ("1.2".equals(path)) {
                throw new FileNotFoundException("version template absent");
            }
            out.get().write(java.util.Objects.toString(path, "flat").getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(storage).downResource(any(), eq("templates/config.ftl"), any());
        try (MockedStatic<StorageUtils> mocked = mockStatic(StorageUtils.class)) {
            mocked.when(StorageUtils::getMetaStorage).thenReturn(storage);
            for (String path : java.util.List.of("1.0", "1.1", "1.2")) {
                MockHttpServletResponse response = new MockHttpServletResponse();
                service.downloadTemplate("datacluster-physical", "APISIX", "config.ftl", path, response);
                if ("1.2".equals(path)) {
                    assertThat(response.getStatus()).isEqualTo(404);
                    assertThat(response.getErrorMessage()).contains("APISIX", path, "config.ftl");
                    assertThat(response.getContentAsByteArray()).isEmpty();
                } else {
                    assertThat(response.getStatus()).isEqualTo(200);
                    assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(path);
                }
            }
        }
    }

    @Test
    void versionedDownloadCannotBypassMissingCoordinatesOrUnavailableStorage() throws Exception {
        try (
                MockedStatic<StorageUtils> storage = mockStatic(StorageUtils.class);
                MockedStatic<NexusFacade> nexus = mockStatic(NexusFacade.class)) {
            storage.when(StorageUtils::getMetaStorage).thenThrow(new IllegalStateException("disabled"));
            var raw = mock(RawRepoClient.class);
            var client = mock(CommonNexusClient.class);
            nexus.when(NexusFacade::getRawRepoClient).thenReturn(raw);
            nexus.when(NexusFacade::getCommonClient).thenReturn(client);
            var unavailable = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "APISIX", "config.ftl", "1.2", unavailable);
            assertThat(unavailable.getStatus()).isEqualTo(503);
            assertThat(unavailable.getErrorMessage()).contains("APISIX", "1.2", "config.ftl");
            var invalid = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "", "config.ftl", "1.2", invalid);
            assertThat(invalid.getStatus()).isEqualTo(400);
            nexus.verifyNoInteractions();
        }
    }

    @Test
    void rejectsInvalidVersionPathBeforeAccessingStorage() throws Exception {
        for (String path : java.util.List.of("../1.1", "/1.1", "versions/../1.1", "1.1%2Fetc", "script")) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "APISIX", "config.ftl", path, response);
            assertThat(response.getStatus()).isEqualTo(400);
        }
    }

    @Test
    void resolvesFrameCodeOnlyWhenServiceBelongsToOneFramework() throws Exception {
        when(frameService.list(any(QueryWrapper.class))).thenReturn(List.of(
                new FrameServiceEntity().setFrameCode("datacluster-physical")));

        MetaStorage metaStorage = mock(MetaStorage.class);
        doAnswer(invocation -> {
            MetaStorage.OutputStreamSupplier supplier = invocation.getArgument(2);
            supplier.get().write("meta-content".getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(metaStorage).downResource(any(), anyString(), any());

        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);

            MockHttpServletResponse response = new MockHttpServletResponse();
            service.downloadTemplate(null, "YARN", "fair-scheduler.ftl", response);

            assertThat(response.getStatus()).isEqualTo(200);
            verify(metaStorage).downResource(
                    argThat(item -> "datacluster-physical".equals(item.getFramework())
                            && "YARN".equals(item.getServiceName())),
                    eq("templates/fair-scheduler.ftl"),
                    any());
        }
    }

    @Test
    void rejectsAmbiguousServiceNameWithoutFrameCode() throws Exception {
        when(frameService.list(any(QueryWrapper.class))).thenReturn(List.of(
                new FrameServiceEntity().setFrameCode("datacluster-physical-v1"),
                new FrameServiceEntity().setFrameCode("datacluster-physical-v2")));

        MockHttpServletResponse response = new MockHttpServletResponse();
        service.downloadTemplate(null, "YARN", "fair-scheduler.ftl", response);

        assertThat(response.getStatus()).isEqualTo(400);
    }

    @Test
    void rejectsUnsafeTemplateAndCoordinatePaths() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        service.downloadTemplate("datacluster-physical", "YARN", "../service_ddl.json", response);
        assertThat(response.getStatus()).isEqualTo(400);

        response = new MockHttpServletResponse();
        service.downloadTemplate("../datacluster-physical", "YARN", "yarn-env.ftl", response);
        assertThat(response.getStatus()).isEqualTo(400);
    }

    @Test
    void flatDefinitionStillSurfacesStorageReadErrors() throws Exception {
        var storage = mock(MetaStorage.class);
        doThrow(new IllegalStateException("repository failed")).when(storage).downResource(any(), anyString(), any());
        try (
                MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class);
                MockedStatic<NexusFacade> nexus = mockStatic(NexusFacade.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(storage);
            assertThatThrownBy(() -> service.downloadTemplate("datacluster-physical", "APISIX", "config.ftl", new MockHttpServletResponse()))
                    .isInstanceOf(IllegalStateException.class).hasMessage("repository failed");
            nexus.verifyNoInteractions();
        }
    }

    @Test
    void fallsBackToFlatPathWhenMetaStorageMisses() throws Exception {
        MetaStorage metaStorage = mock(MetaStorage.class);
        doThrow(new FileNotFoundException("not found in meta"))
                .when(metaStorage).downResource(any(), anyString(), any());

        RawRepoClient rawRepoClient = mock(RawRepoClient.class);
        when(rawRepoClient.getNexusRawObjectUrl("/template/legacy.ftl"))
                .thenReturn("http://nexus/repository/raw/template/legacy.ftl");
        CommonNexusClient commonClient = mock(CommonNexusClient.class);
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write("flat-content".getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(commonClient).download(eq("http://nexus/repository/raw/template/legacy.ftl"), any());

        try (
                MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class);
                MockedStatic<NexusFacade> nexusFacade = mockStatic(NexusFacade.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            nexusFacade.when(NexusFacade::getRawRepoClient).thenReturn(rawRepoClient);
            nexusFacade.when(NexusFacade::getCommonClient).thenReturn(commonClient);

            MockHttpServletResponse response = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "APISIX", "legacy.ftl", response);

            assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("flat-content");
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void returns404WhenNeitherMetaStorageNorFlatPathHasTheTemplate() throws Exception {
        MetaStorage metaStorage = mock(MetaStorage.class);
        doThrow(new FileNotFoundException("not found in meta"))
                .when(metaStorage).downResource(any(), anyString(), any());

        RawRepoClient rawRepoClient = mock(RawRepoClient.class);
        when(rawRepoClient.getNexusRawObjectUrl(anyString())).thenReturn("http://nexus/repository/raw/template/missing.ftl");
        CommonNexusClient commonClient = mock(CommonNexusClient.class);
        doThrow(new FileNotFoundException("not found in flat path"))
                .when(commonClient).download(anyString(), any());

        try (
                MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class);
                MockedStatic<NexusFacade> nexusFacade = mockStatic(NexusFacade.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            nexusFacade.when(NexusFacade::getRawRepoClient).thenReturn(rawRepoClient);
            nexusFacade.when(NexusFacade::getCommonClient).thenReturn(commonClient);

            MockHttpServletResponse response = new MockHttpServletResponse();
            service.downloadTemplate("datacluster-physical", "APISIX", "missing.ftl", response);

            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getContentAsByteArray()).isEmpty();
        }
    }
}
