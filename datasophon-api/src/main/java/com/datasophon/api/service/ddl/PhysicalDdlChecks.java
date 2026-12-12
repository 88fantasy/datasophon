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

import com.datasophon.api.service.ddl.OfflineServiceMetadata.Finding;
import com.datasophon.common.Constants;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.alibaba.fastjson2.JSONObject;

/** Static rules for one service version. Does not invoke runners, render templates or contact storage. */
final class PhysicalDdlChecks {

    private static final Set<String> TYPES = Set.of("input", "password", "textarea", "select", "multipleSelect",
            "slider", "number", "switch", "multiple", "multipleWithKey", "multipleWithMap");
    private static final Set<String> BUILTINS = Set.of(Constants.XML, Constants.PROPERTIES, Constants.PROPERTIES2,
            Constants.PROPERTIES3);
    private final List<Finding> findings;
    private final Set<String> parameters = new HashSet<>();

    PhysicalDdlChecks(List<Finding> findings) {
        this.findings = findings;
    }

    private void error(String rule, String field) {
        findings.add(new Finding("ERROR", rule, field));
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    void check(Path dir, ServiceInfo info, JSONObject raw) {
        if (blank(info.getName())) {
            error("REQUIRED", "name");
        }
        if (blank(info.getVersion())) {
            error("REQUIRED", "version");
        }
        if (info.getDependencies() == null) {
            error("REQUIRED", "dependencies");
        }
        if (info.getArch() == null || info.getArch().isEmpty()) {
            error("REQUIRED", "arch");
        } else {
            info.getArch().forEach((name, arch) -> {
                if (arch == null || blank(arch.getDecompressPackageName())) {
                    error("REQUIRED", "arch." + name + ".decompressPackageName");
                }
            });
        }
        checkParameters(info);
        checkRoles(info, raw);
        if (info.getConfigWriter() == null || info.getConfigWriter().getGenerators() == null) {
            error("REQUIRED", "configWriter.generators");
        } else {
            var generators = info.getConfigWriter().getGenerators();
            for (int i = 0; i < generators.size(); i++) {
                checkGenerator(dir.resolve("templates"), generators.get(i), "configWriter.generators[" + i + "]");
            }
        }
    }

    private void checkParameters(ServiceInfo info) {
        if (info.getParameters() == null) {
            error("REQUIRED", "parameters");
            return;
        }
        for (int i = 0; i < info.getParameters().size(); i++) {
            var param = info.getParameters().get(i);
            String field = "parameters[" + i + "]";
            if (param == null || blank(param.getName()) || !parameters.add(param.getName())) {
                error("PARAMETER_NAME", field + ".name");
                continue;
            }
            String type = param.getType();
            if (blank(type) || !TYPES.contains(type)) {
                error("PARAMETER_TYPE", field + ".type");
                continue;
            }
            if (!matches(type, param.getDefaultValue())) {
                error("PARAMETER_VALUE", field + ".defaultValue");
            }
            if (!matches(type, param.getValue())) {
                error("PARAMETER_VALUE", field + ".value");
            }
        }
    }

    private static boolean matches(String type, Object value) {
        if (value == null || value instanceof String text && OfflineServiceMetadata.VARIABLE.matcher(text).find()) {
            return true;
        }
        return switch (type) {
            case "switch" -> value instanceof Boolean;
            case "slider", "number" -> value instanceof Number || value.toString().matches("-?\\d+(\\.\\d+)?");
            case "multiple", "multipleWithKey", "multipleWithMap", "multipleSelect" -> value instanceof List<?> || "".equals(value);
            default -> value instanceof String || value instanceof Number;
        };
    }

    private void checkRoles(ServiceInfo info, JSONObject raw) {
        if (info.getRoles() == null || info.getRoles().isEmpty()) {
            error("REQUIRED", "roles");
            return;
        }
        Set<String> names = new HashSet<>();
        for (int i = 0; i < info.getRoles().size(); i++) {
            var role = info.getRoles().get(i);
            String field = "roles[" + i + "]";
            if (role == null || blank(role.getName()) || !names.add(role.getName())) {
                error("ROLE_NAME", field + ".name");
                continue;
            }
            if (role.getRoleType() == null) {
                error("ROLE_TYPE", field + ".roleType");
            }
            if (!blank(role.getJmxPortParam()) && !parameters.contains(role.getJmxPortParam())) {
                error("UNKNOWN_PARAMETER", field + ".jmxPortParam");
            }
            if (role.getPortParams() != null) {
                for (int j = 0; j < role.getPortParams().size(); j++) {
                    if (!parameters.contains(role.getPortParams().get(j))) {
                        error("UNKNOWN_PARAMETER", field + ".portParams[" + j + "]");
                    }
                }
            }
            if (role.getStatusRunner() != null) {
                checkRunner(role, raw.getJSONArray("roles").getJSONObject(i).getJSONObject("statusRunner"), field + ".statusRunner");
            }
        }
    }

    private void checkRunner(ServiceRoleInfo role, JSONObject raw, String field) {
        var runner = role.getStatusRunner();
        if (blank(runner.getProgram())) {
            if (role.getRoleType() == ServiceRoleType.CLIENT) {
                findings.add(new Finding("WARNING", "CLIENT_WITHOUT_PROBE", field + ".program"));
            } else {
                error("STATUS_PROGRAM", field + ".program");
            }
        }
        try {
            if (Long.parseLong(runner.getTimeout()) <= 0) {
                error("STATUS_TIMEOUT", field + ".timeout");
            }
        } catch (NumberFormatException e) {
            error("STATUS_TIMEOUT", field + ".timeout");
        }
        if (runner.getArgs() == null || runner.getArgs().contains(null)) {
            error("STATUS_ARGS", field + ".args");
        }
        // ServiceRoleRunner has no exit-code mapping. ShellUtils accepts only exit 0.
        for (String key : raw.keySet()) {
            if (key.toLowerCase(Locale.ROOT).contains("exitcode")) {
                error("UNSUPPORTED_EXIT_CODE", field + "." + key);
            }
        }
    }

    private void checkGenerator(Path templates, Generators generator, String field) {
        if (generator == null || blank(generator.getFilename())) {
            error("REQUIRED", field + ".filename");
            return;
        }
        if (generator.getIncludeParams() == null) {
            error("REQUIRED", field + ".includeParams");
        } else {
            for (int i = 0; i < generator.getIncludeParams().size(); i++) {
                if (!parameters.contains(generator.getIncludeParams().get(i))) {
                    // The loader skips these keys instead of failing the import.
                    findings.add(new Finding("WARNING", "IGNORED_PARAMETER", field + ".includeParams[" + i + "]"));
                }
            }
        }
        String format = generator.getConfigFormat();
        String name = generator.getTemplateName();
        if (Constants.YAML.equals(format)) {
            return;
        }
        if (format != null && BUILTINS.contains(format)) {
            findings.add(new Finding("UNVERIFIED", "WORKER_TEMPLATE", field + ".configFormat"));
            return;
        }
        String ref = field + ".templateName";
        if (blank(name)) {
            error("MISSING_TEMPLATE", ref);
        } else if (OfflineServiceMetadata.VARIABLE.matcher(name).find()) {
            findings.add(new Finding("UNVERIFIED", "DYNAMIC_TEMPLATE", ref));
        } else if (!safeTemplate(templates, name)) {
            error("INVALID_TEMPLATE", ref);
        } else if (!Files.isRegularFile(templates.resolve(name))) {
            if (name.endsWith(".ftl") && BUILTINS.contains(name.substring(0, name.length() - 4))) {
                findings.add(new Finding("UNVERIFIED", "WORKER_TEMPLATE", ref));
            } else {
                error("MISSING_TEMPLATE", ref);
            }
        }
    }

    private static boolean safeTemplate(Path templates, String name) {
        try {
            Path path = Path.of(name);
            if (path.isAbsolute() || Files.isSymbolicLink(templates)) {
                return false;
            }
            for (Path component : path) {
                templates = templates.resolve(component);
                if (component.toString().equals("..") || Files.isSymbolicLink(templates)) {
                    return false;
                }
            }
            return true;
        } catch (InvalidPathException e) {
            return false;
        }
    }
}
