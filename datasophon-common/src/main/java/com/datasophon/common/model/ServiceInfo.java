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

package com.datasophon.common.model;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class ServiceInfo {

    @NotBlank(message = "name字段不能为空")
    private String name;

    private String label;

    @NotBlank(message = "version字段不能为空")
    private String version;

    private String description;

    @NotEmpty(message = "roles字段不能为空")
    private List<ServiceRoleInfo> roles;

    private List<HookConfig> serviceHooks;

    private List<ServiceConfig> parameters;

    @NotNull(message = "dependencies字段不能为空")
    private List<String> dependencies;

    private ConfigWriter configWriter;

    /**
     * 创建解压目录
     */
    private Boolean createDecompressDir;

    // Preserve the map iteration order used in stored service definitions and their digests.
    @JsonDeserialize(as = HashMap.class)
    private Map<String, ArchInfo> arch;

    private DsSchemaUpgradePolicy schemaUpgrade;

    private ServiceUpgradePolicy upgradePolicy;

    public ServiceUpgradePolicy resolveUpgradePolicy() {
        if (upgradePolicy != null) {
            return upgradePolicy;
        }
        return ServiceUpgradePolicy.fromLegacy(schemaUpgrade);
    }

    private ExternalLink externalLink;

    /**
     * @deprecated
     */
    @Deprecated
    private Integer sortNum;

    private String type;

}
