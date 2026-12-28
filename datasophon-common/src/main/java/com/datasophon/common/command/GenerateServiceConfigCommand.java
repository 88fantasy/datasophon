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

package com.datasophon.common.command;

import com.datasophon.common.model.Generators;
import com.datasophon.common.model.HookConfig;
import com.datasophon.common.model.RunAs;
import com.datasophon.common.model.ServiceConfig;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.Data;

@Data
public class GenerateServiceConfigCommand implements Serializable, ServiceRoleResource {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private OtelRestart restartTarget;

    private static final long serialVersionUID = -4211566568993105684L;

    private Integer clusterId;

    // Master-side correlation only. Legacy Workers must receive the same JSON payload.
    @JsonIgnore
    private Integer serviceInstanceId;

    @JsonIgnore
    private String hostCommandId;

    private String serviceName;

    /**
     * 所属框架代码（如 datacluster-physical），用于 Worker 向 Master 按服务坐标下载模板，
     * 对应 meta 存储路径 /meta/{frameCode}/{serviceName}/templates/{templateName}
     */
    private String frameCode;

    private String metaPath;

    private String decompressPackageName;
    /**
     * 创建解压目录
     */
    private Boolean createDecompressDir;

    private Integer myid;

    @JsonIgnore
    private Map<Generators, List<ServiceConfig>> cofigFileMap;

    private String serviceRoleName;

    private RunAs runAs;

    private String packageName;

    private List<HookConfig> hooks;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String upgradeId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String expectedPackageSha256;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String installCommandId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private com.datasophon.common.model.DsCommandIdentity dsCommandIdentity;

}
