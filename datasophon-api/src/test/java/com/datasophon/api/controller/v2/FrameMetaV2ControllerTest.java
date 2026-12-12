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

package com.datasophon.api.controller.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.load.LoadServiceMeta;
import com.datasophon.api.load.MetaReloadResult;
import com.datasophon.api.security.SystemAdminGuard;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class FrameMetaV2ControllerTest {

    @Test
    void refreshRequiresAdminAndReturnsReloadDiff() {
        LoadServiceMeta loadServiceMeta = mock(LoadServiceMeta.class);
        SystemAdminGuard adminGuard = mock(SystemAdminGuard.class);
        MetaReloadResult reloadResult = new MetaReloadResult();
        reloadResult.setPhysicalTotal(2);
        reloadResult.setPhysicalLoaded(2);
        reloadResult.setCreated(List.of("DDP-1.2.1/APISIX@3.11.0"));
        when(loadServiceMeta.reloadAllMeta()).thenReturn(reloadResult);

        FrameMetaV2Controller controller = new FrameMetaV2Controller(loadServiceMeta, adminGuard);
        ApiResponse<MetaReloadResult> response = controller.refresh();

        verify(adminGuard).requireAdmin();
        assertThat(response.getData().getCreated()).containsExactly("DDP-1.2.1/APISIX@3.11.0");
    }

    @Test
    void refreshRejectsNonAdminBeforeReloading() {
        LoadServiceMeta loadServiceMeta = mock(LoadServiceMeta.class);
        SystemAdminGuard adminGuard = mock(SystemAdminGuard.class);
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(adminGuard).requireAdmin();

        FrameMetaV2Controller controller = new FrameMetaV2Controller(loadServiceMeta, adminGuard);

        assertThatThrownBy(controller::refresh)
                .isInstanceOf(ResponseStatusException.class);
        verify(loadServiceMeta, never()).reloadAllMeta();
    }
}
