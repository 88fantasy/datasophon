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

package com.datasophon.common.storage.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.common.model.uni.NexusUri;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.client.CommonNexusClient;
import com.datasophon.common.utils.nexus.client.RawRepoClient;
import com.datasophon.common.utils.nexus.vo.Component;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.sun.net.httpserver.HttpServer;

class NexusMetaStorageTest {

    private MockedStatic<NexusFacade> facade;
    private CommonNexusClient commonClient;
    private RawRepoClient rawRepoClient;
    private NexusMetaStorage storage;

    @BeforeEach
    void setUp() {
        facade = mockStatic(NexusFacade.class);
        commonClient = mock(CommonNexusClient.class);
        rawRepoClient = mock(RawRepoClient.class);
        facade.when(NexusFacade::getCommonClient).thenReturn(commonClient);
        facade.when(NexusFacade::getRawRepoClient).thenReturn(rawRepoClient);
        storage = new NexusMetaStorage();
    }

    @AfterEach
    void tearDown() {
        facade.close();
    }

    @Test
    void listServicePhysicalScansThreeLayoutsAndIgnoresReservedDirectories() throws Exception {
        Component flatDs = new Component();
        flatDs.setName("/meta/DDP-1.2.1/DS/service_ddl.json");
        Component flatInvalid = new Component();
        flatInvalid.setName("/meta/DDP-1.2.1/service_ddl.json");
        Component versionedApisix = new Component();
        versionedApisix.setName("/meta/DDP-1.2.1/APISIX/versions/3.11.0/service_ddl.json");

        Component standard = new Component();
        standard.setName("/meta/DDP-1.2.1/DS/3.4.3/service_ddl.json");
        Component reserved = new Component();
        reserved.setName("/meta/DDP-1.2.1/DS/templates/service_ddl.json");
        when(commonClient.listMatchedItem("raw", "/meta/*/*/*/service_ddl.json"))
                .thenReturn(List.of(standard, reserved));
        when(commonClient.listMatchedItem("raw", "/meta/*/*/service_ddl.json"))
                .thenReturn(List.of(flatDs, flatInvalid));
        when(commonClient.listMatchedItem("raw", "/meta/*/*/versions/*/service_ddl.json"))
                .thenReturn(List.of(versionedApisix));

        List<ServiceMetaItem> items = storage.listService(MetaStorage.PHYSICAL);
        assertEquals(3, items.size());

        assertEquals("DDP-1.2.1", items.get(0).getFramework());
        assertEquals("DS", items.get(0).getServiceName());
        assertEquals("", items.get(0).getVersionPath());
        assertEquals("3.4.3", items.get(1).getVersionPath());

        assertEquals("DDP-1.2.1", items.get(2).getFramework());
        assertEquals("APISIX", items.get(2).getServiceName());
        assertEquals("versions/3.11.0", items.get(2).getVersionPath());
    }

    @Test
    void getServiceDdlResolvesVersionedAndFlatPaths() throws Exception {
        ServiceMetaItem versioned = new ServiceMetaItem();
        versioned.setType(MetaStorage.PHYSICAL);
        versioned.setFramework("DDP-1.2.1");
        versioned.setServiceName("APISIX");
        versioned.setVersionPath("versions/3.11.0");

        when(rawRepoClient.getNexusRawObjectUrl("/meta/DDP-1.2.1/APISIX/versions/3.11.0/service_ddl.json"))
                .thenReturn("http://nexus:8081/repository/raw/meta/DDP-1.2.1/APISIX/versions/3.11.0/service_ddl.json");
        doAnswer(invocation -> {
            OutputStream out = invocation.getArgument(1);
            out.write("{\"name\":\"APISIX\",\"version\":\"3.11.0\"}".getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(commonClient).download(anyString(), any(OutputStream.class));

        String ddl = storage.getServiceDdL(versioned);
        assertEquals("{\"name\":\"APISIX\",\"version\":\"3.11.0\"}", ddl);
    }

    @Test
    void physicalDdlUsesOneUtf8PutAtTheRecordedPathAndDoesNotFollowRedirects() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(exchange.getRequestMethod() + " " + path + " " + body);
                if (path.contains("/redirect/")) {
                    exchange.getResponseHeaders().set("Location", "/unexpected");
                    exchange.sendResponseHeaders(307, -1);
                } else {
                    exchange.sendResponseHeaders(201, -1);
                }
            }
        });
        server.start();
        try {
            var uri = new NexusUri();
            uri.setUri("http://127.0.0.1:" + server.getAddress().getPort());
            facade.when(NexusFacade::getNexusUri).thenReturn(uri);
            var item = new ServiceMetaItem();
            item.setFramework("DDP");
            item.setType(MetaStorage.PHYSICAL);
            item.setServiceName("DS");
            String ddl = "{\"description\":\"调度组件\"}";
            for (String path : List.of("", "3.4.3", "versions/3.4.3")) {
                item.setVersionPath(path);
                storage.saveServiceDdl(item, ddl);
            }
            item.setVersionPath("redirect");
            assertThrows(java.io.IOException.class, () -> storage.saveServiceDdl(item, ddl));
            item.setVersionPath("../other");
            assertThrows(IllegalArgumentException.class, () -> storage.saveServiceDdl(item, ddl));
            item.setVersionPath("");
            item.setServiceName("DS?other");
            assertThrows(IllegalArgumentException.class, () -> storage.saveServiceDdl(item, ddl));
            assertEquals(List.of(
                    "PUT /repository/raw/meta/DDP/DS/service_ddl.json " + ddl,
                    "PUT /repository/raw/meta/DDP/DS/3.4.3/service_ddl.json " + ddl,
                    "PUT /repository/raw/meta/DDP/DS/versions/3.4.3/service_ddl.json " + ddl,
                    "PUT /repository/raw/meta/DDP/DS/redirect/service_ddl.json " + ddl), requests);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void removingFlatPathPreservesRemoteVersionDirectory() throws Exception {
        var versioned = new Component();
        versioned.setName("/meta/DDP-1.2.1/DS/3.4.4/service_ddl.json");
        when(commonClient.listMatchedItem("raw", "/meta/*/*/*/service_ddl.json")).thenReturn(List.of(versioned));

        storage.removeMetaByPath("DDP-1.2.1", "DS", "");

        verify(rawRepoClient).removeFileFromRawRepo("/meta/DDP-1.2.1/DS/service_ddl.json");
        verifyNoMoreInteractions(rawRepoClient);
    }

    @Test
    void removingFlatPathRemovesServiceFolderWhenNoRemoteVersionsRemain() throws Exception {
        var flat = new Component();
        flat.setName("/meta/DDP-1.2.1/DS/service_ddl.json");
        when(commonClient.listMatchedItem("raw", "/meta/*/*/service_ddl.json")).thenReturn(List.of(flat));

        storage.removeMetaByPath("DDP-1.2.1", "DS", "");

        verify(rawRepoClient).removeFolderFromRawRepo("/meta/DDP-1.2.1/DS/");
        verifyNoMoreInteractions(rawRepoClient);
    }

    @Test
    void removesOnlyTheRecordedMetadataPath() {
        storage.removeMetaByPath("DDP-1.2.1", "APISIX", "3.11.0");
        storage.removeMetaByPath("DDP-1.2.1", "APISIX", "versions/3.8.0");
        storage.removeFlatPhysicalDdl("DDP-1.2.1", "APISIX");
        verify(rawRepoClient).removeFolderFromRawRepo("/meta/DDP-1.2.1/APISIX/3.11.0/");
        verify(rawRepoClient).removeFolderFromRawRepo("/meta/DDP-1.2.1/APISIX/versions/3.8.0/");
        verify(rawRepoClient).removeFileFromRawRepo("/meta/DDP-1.2.1/APISIX/service_ddl.json");
        assertThrows(IllegalArgumentException.class,
                () -> storage.removeMetaByPath("DDP-1.2.1", "APISIX", "../3.11.0"));
    }
}
