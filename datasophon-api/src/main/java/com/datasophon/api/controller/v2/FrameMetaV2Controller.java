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

import com.datasophon.api.controller.ApiController;
import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.load.LoadServiceMeta;
import com.datasophon.api.load.MetaReloadResult;
import com.datasophon.api.security.SystemAdminGuard;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * v2 服务元数据同步入口，供管理员在前端手动刷新 Nexus 上的服务 DDL 与版本发现。
 */
@RestController
@RequestMapping("/v2/frame/meta")
public class FrameMetaV2Controller extends ApiController {

    private final LoadServiceMeta loadServiceMeta;
    private final SystemAdminGuard adminGuard;

    public FrameMetaV2Controller(LoadServiceMeta loadServiceMeta, SystemAdminGuard adminGuard) {
        this.loadServiceMeta = loadServiceMeta;
        this.adminGuard = adminGuard;
    }

    @PostMapping("/refresh")
    public ApiResponse<MetaReloadResult> refresh() {
        adminGuard.requireAdmin();
        return ApiResponse.ok(loadServiceMeta.reloadAllMeta());
    }
}
