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

import com.datasophon.api.service.ddl.MetadataDiagnostic;

import java.util.ArrayList;
import java.util.List;

import lombok.Data;

/**
 * 一次全量服务元数据刷新的统计结果。
 */
@Data
public class MetaReloadResult {

    private int physicalTotal;

    private int physicalLoaded;

    private int k8sTotal;

    private int k8sLoaded;

    private List<String> errors = new ArrayList<>();

    private List<MetadataDiagnostic> diagnostics = new ArrayList<>();

    private List<String> created = new ArrayList<>();

    private List<String> updated = new ArrayList<>();

    private boolean metaStorageAvailable = true;
}
