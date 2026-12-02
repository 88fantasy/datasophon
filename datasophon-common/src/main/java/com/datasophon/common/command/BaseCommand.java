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

import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceRoleRunner;

import java.io.Serializable;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.Data;

@Data
public class BaseCommand implements Serializable, ServiceRoleResource {

    private static final long serialVersionUID = -1495156573211152639L;

    private String frameCode;

    private String serviceName;

    private String serviceRoleName;

    private ServiceRoleType serviceRoleType;

    private String hostCommandId;

    private String packageName;

    private Integer clusterId;

    private String decompressPackageName;

    private ServiceRoleRunner startRunner;

    private ServiceRoleRunner stopRunner;

    private ServiceRoleRunner statusRunner;

    private ServiceRoleRunner restartRunner;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String upgradeId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String expectedPackageSha256;

    // Independent of directory ownership: old-role STOP belongs to the same command fence.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private com.datasophon.common.model.DsCommandIdentity dsCommandIdentity;
}
