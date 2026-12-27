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
import com.datasophon.common.utils.JacksonUtils;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Static rules for one service version. Never execute runners or render templates. */
final class PhysicalDdlChecks {

    private static final Set<String> TYPES = Set.of("input", "password", "textarea", "select", "multipleSelect",
            "slider", "number", "switch", "multiple", "multipleWithKey", "multipleWithMap");
    private static final Set<String> BUILTINS = Set.of(Constants.XML, Constants.PROPERTIES, Constants.PROPERTIES2,
            Constants.PROPERTIES3);
    private static final Set<String> EXIT_CODE_KEYS = Set.of("exitcode", "exitcodes", "successexitcode", "successexitcodes",
            "failureexitcode", "failureexitcodes", "exitcodemap", "exitcodemapping");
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

    // Model binding can coerce malformed runners or reject the entire model. Bind the other fields
    // separately so the original probe and its variables remain available for field-level checks.
    static ServiceInfo bindServiceInfo(Map<String, Object> raw) {
        if (raw.get("roles") == null) {
            return JacksonUtils.getInstance().convertValue(raw, ServiceInfo.class);
        }
        if (!(raw.get("roles") instanceof List<?> roles)) {
            throw new IllegalArgumentException("Expected a roles array");
        }
        var model = new LinkedHashMap<>(raw);
        var copies = new ArrayList<>(roles.size());
        for (Object item : roles) {
            if (item instanceof Map<?, ?> role && role.containsKey("statusRunner")) {
                var copy = new LinkedHashMap<>(role);
                copy.remove("statusRunner");
                copies.add(copy);
            } else {
                copies.add(item);
            }
        }
        model.put("roles", copies);
        return JacksonUtils.getInstance().convertValue(model, ServiceInfo.class);
    }

    enum Template {
        PRESENT, MISSING, INVALID, EMPTY, READ_FAILED
    }

    static Function<String, Template> localTemplates(Path templates) {
        return name -> {
            if (!safeTemplate(templates, name)) {
                return Template.INVALID;
            }
            return Files.isRegularFile(templates.resolve(name)) ? Template.PRESENT : Template.MISSING;
        };
    }

    void check(Function<String, Template> templates, ServiceInfo info, Map<String, Object> raw) {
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
                checkGenerator(templates, generators.get(i), "configWriter.generators[" + i + "]");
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

    private void checkRoles(ServiceInfo info, Map<String, Object> raw) {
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
            if (((List<?>) raw.get("roles")).get(i) instanceof Map<?, ?> definition && definition.containsKey("statusRunner")) {
                checkRunner(role.getRoleType(), definition.get("statusRunner"), field + ".statusRunner");
            }
        }
    }

    private void checkRunner(ServiceRoleType roleType, Object value, String field) {
        if (!(value instanceof Map<?, ?> raw)) {
            error("STATUS_RUNNER", field);
            return;
        }
        Object program = raw.get("program");
        if (program != null && !(program instanceof String)) {
            error("STATUS_PROGRAM", field + ".program");
        } else if (blank((String) program)) {
            if (roleType == ServiceRoleType.CLIENT) {
                findings.add(new Finding("WARNING", "CLIENT_WITHOUT_PROBE", field + ".program"));
            } else {
                error("STATUS_PROGRAM", field + ".program");
            }
        }
        try {
            if (Long.parseLong(String.valueOf(raw.get("timeout"))) <= 0) {
                error("STATUS_TIMEOUT", field + ".timeout");
            }
        } catch (NumberFormatException e) {
            error("STATUS_TIMEOUT", field + ".timeout");
        }
        if (!(raw.get("args") instanceof List<?> args) || !args.stream().allMatch(String.class::isInstance)) {
            error("STATUS_ARGS", field + ".args");
        }
        // ServiceRoleRunner has no exit-code mapping. ShellUtils accepts only exit 0.
        for (Object key : raw.keySet()) {
            if (EXIT_CODE_KEYS.contains(key.toString().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT))) {
                error("UNSUPPORTED_EXIT_CODE", field + "." + key);
            }
        }
    }

    private void checkGenerator(Function<String, Template> templates, Generators generator, String field) {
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
        } else {
            switch (templates.apply(name)) {
                case PRESENT -> {
                    // Nothing to report.
                }
                case MISSING -> {
                    if (name.endsWith(".ftl") && BUILTINS.contains(name.substring(0, name.length() - 4))) {
                        findings.add(new Finding("UNVERIFIED", "WORKER_TEMPLATE", ref));
                    } else {
                        error("MISSING_TEMPLATE", ref);
                    }
                }
                case INVALID -> error("INVALID_TEMPLATE", ref);
                case EMPTY -> error("EMPTY_TEMPLATE", ref);
                case READ_FAILED -> error("TEMPLATE_READ_FAILED", ref);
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
