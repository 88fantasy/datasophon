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

package com.datasophon.api.service.ddl;

import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.common.Constants;
import com.datasophon.common.storage.vo.ServiceMetaItem;

import java.util.regex.Pattern;

/** Only identifiers and fixed reasons may leave the loader. Parser, transport and SQL messages can contain secrets. */
public record MetadataDiagnostic(String framework, String service, String version, String file,
                                 String severity, String rule, String field, String reason, boolean blocking) {

    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}\\p{N}_.+\\-]{1,256}");
    private static final Pattern FIELD = Pattern.compile("[\\w.$\\[\\]\\-]{1,256}");

    private static String identifier(String value) {
        return value != null && IDENTIFIER.matcher(value).matches() ? value : "?";
    }

    static MetadataDiagnostic of(ServiceMetaItem item, String version, String severity, String rule, String field, boolean blocking) {
        String service = identifier(item.getServiceName());
        String path = item.getVersionPath();
        String file = service + "/";
        if (path != null && !path.isEmpty()) {
            file += (path.startsWith("versions/") ? "versions/" : "") + identifier(path.substring(path.lastIndexOf('/') + 1)) + "/";
        }
        return new MetadataDiagnostic(identifier(item.getFramework()), service, identifier(version), file + Constants.SERVICE_DDL,
                severity, rule, FIELD.matcher(field).matches() ? field : "$", reason(rule), blocking);
    }

    public static MetadataDiagnostic listFailure() {
        return new MetadataDiagnostic("?", "?", "?", "meta/", "ERROR", "DDL_LIST_FAILED", "$", "列举物理服务定义失败，请检查存储连接与权限。", true);
    }

    public String message() {
        return framework + "/" + service + "@" + version + " " + file + " [" + rule + "] " + field + " " + reason;
    }

    private static String reason(String rule) {
        return switch (rule) {
            case "DDL_READ_FAILED" -> "读取服务定义失败，请检查存储连接与权限。";
            case "DDL_MISSING" -> "服务定义文件不存在。";
            case "EMPTY_DDL" -> "服务定义文件为空。";
            case "INVALID_JSON" -> "服务定义不是有效的 JSON 对象。";
            case "INVALID_DDL" -> "服务定义无法解析为服务模型。";
            case "SERVICE_DIRECTORY" -> "服务名称与目录不一致。";
            case "VERSION_DIRECTORY" -> "服务版本与目录不一致。";
            case "UNSUPPORTED_LAYOUT" -> "元数据路径不合法。";
            case "DUPLICATE_SERVICE_VERSION" -> "同一服务版本存在多个元数据路径。";
            case "MIGRATION_TIMEOUT" -> "migrationTimeoutSeconds 必须为 60–86400 的整数。";
            case "REQUIRED" -> "缺少必填字段或字段为空。";
            case "PARAMETER_NAME", "ROLE_NAME" -> "名称为空或重复。";
            case "PARAMETER_TYPE", "ROLE_TYPE" -> "不支持的类型。";
            case "PARAMETER_VALUE" -> "参数值与声明类型不匹配。";
            case "UNKNOWN_PARAMETER" -> "引用了未声明的参数。";
            case "IGNORED_PARAMETER" -> "生成器将忽略未声明的参数。";
            case "STATUS_PROGRAM", "STATUS_RUNNER", "STATUS_TIMEOUT", "STATUS_ARGS" -> "状态探测配置无效。";
            case "UNSUPPORTED_EXIT_CODE" -> "不支持自定义探测退出码。";
            case "CLIENT_WITHOUT_PROBE" -> "客户端未配置探测程序。";
            case "UNKNOWN_ROLE" -> "引用的角色不存在。";
            case "DEPENDENCY_NAME" -> "依赖服务名为空。";
            case "DEPENDENCY_CYCLE" -> "服务依赖形成环。";
            case "ROLE_TARGET", "DEPENDENCY_TARGET" -> "无法唯一确定引用的服务版本。";
            case "MISSING_TEMPLATE" -> "缺少非内置模板。";
            case "INVALID_TEMPLATE" -> "模板路径不合法。";
            case "EMPTY_TEMPLATE" -> "模板文件为空。";
            case "TEMPLATE_READ_FAILED" -> "模板读取失败，请检查存储连接与权限。";
            case "DYNAMIC_TEMPLATE", "WORKER_TEMPLATE" -> "模板需在部署时验证。";
            case "TEMPLATE_CHANGED" -> "刷新期间模板已变更，请重新刷新。";
            case "SNAPSHOT_CHANGED" -> "刷新期间服务定义已变更，请重新刷新。";
            case "SNAPSHOT_DELETED" -> "刷新期间服务定义已删除，请重新刷新。";
            case "BEAN_VALIDATION" -> "服务定义未通过字段约束校验。";
            case "PINNED" -> "服务定义已被活动升级固定，拒绝覆盖。";
            case "ROLE_WRITE_FAILED" -> "服务角色写入失败，已取消保存。";
            default -> "服务定义激活失败，请核对数据库与缓存状态。";
        };
    }

    public static final class Rejected extends BusinessHintException {
        private final MetadataDiagnostic diagnostic;

        public Rejected(MetadataDiagnostic diagnostic) {
            super(diagnostic.message());
            this.diagnostic = diagnostic;
        }

        public MetadataDiagnostic diagnostic() {
            return diagnostic;
        }
    }
}
