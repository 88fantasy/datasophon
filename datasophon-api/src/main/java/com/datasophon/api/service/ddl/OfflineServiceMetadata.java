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

import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceInfo;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;

/** Reads physical service definitions without starting Spring or resolving deployment variables. */
public final class OfflineServiceMetadata {

    public record Finding(String severity, String rule, String field) {
    }

    public record Entry(String framework, String file, String service, String version,
                        List<Finding> findings, List<String> runtimeVariables) {
    }

    static final Pattern VARIABLE = Pattern.compile("\\$\\{([\\w.-]+)}");
    private final Function<String, PhysicalDdlChecks.Template> templates;
    private final String relative;
    private final JSONObject raw;
    private final ServiceInfo info;
    private final List<Finding> findings = new ArrayList<>();
    private final Set<String> variables = new TreeSet<>();

    OfflineServiceMetadata(String relative, JSONObject raw, Function<String, PhysicalDdlChecks.Template> templates) {
        this.relative = relative;
        this.templates = templates;
        this.raw = raw;
        ServiceInfo model = null;
        try {
            if (raw != null) {
                model = PhysicalDdlChecks.bindServiceInfo(raw);
            }
        } catch (RuntimeException ignored) {
            // Binding errors may contain credentials. Report only the rule and field.
        }
        info = model;
        if (info == null) {
            findings.add(new Finding("ERROR", "INVALID_DDL", "$"));
        }
    }

    static JSONObject parse(String content) {
        try {
            return JSON.parseObject(content, JSONReader.Feature.DisableReferenceDetect);
        } catch (JSONException | IllegalArgumentException e) {
            return null;
        }
    }

    public static List<Entry> scan(Path root, String framework) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("Expected a physical metadata directory");
        }
        List<OfflineServiceMetadata> inputs = new ArrayList<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.endsWith(Constants.SERVICE_DDL)).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                JSONObject json = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? parse(Files.readString(file)) : null;
                inputs.add(new OfflineServiceMetadata(relative, json, PhysicalDdlChecks.localTemplates(file.getParent().resolve("templates"))));
            }
        }
        if (inputs.isEmpty()) {
            throw new IOException("No service_ddl.json found");
        }
        inputs.sort(Comparator.comparing(input -> input.relative));
        var index = index(inputs);
        index.values().forEach(OfflineServiceMetadata::markDuplicateVersions);
        return inputs.stream().map(input -> input.check(framework, index)).toList();
    }

    static Map<String, List<OfflineServiceMetadata>> index(List<OfflineServiceMetadata> inputs) {
        return inputs.stream()
                .filter(input -> input.info != null && input.info.getName() != null)
                .collect(Collectors.groupingBy(input -> input.info.getName()));
    }

    private String declaredVersion() {
        // Online scans must also count a duplicate whose policy failed model binding.
        return info == null ? raw.getString("version") : info.getVersion();
    }

    // Each scan covers one framework. Both flat and versioned paths can declare the same version.
    static void markDuplicateVersions(List<OfflineServiceMetadata> service) {
        var versions = service.stream()
                .filter(input -> input.declaredVersion() != null && !input.declaredVersion().isBlank())
                .collect(Collectors.groupingBy(OfflineServiceMetadata::declaredVersion));
        for (var definitions : versions.values()) {
            if (definitions.size() > 1) {
                definitions.forEach(input -> input.findings.add(new Finding("ERROR", "DUPLICATE_SERVICE_VERSION", "version")));
            }
        }
    }

    Entry check(String framework, Map<String, List<OfflineServiceMetadata>> index) {
        String[] path = relative.split("/");
        if (info != null) {
            new PhysicalDdlChecks(findings).check(templates, info, raw);
            if (!path[0].equals(info.getName())) {
                findings.add(new Finding("ERROR", "SERVICE_DIRECTORY", "name"));
            }
            if (path.length == 3 && !path[1].equals(info.getVersion())) {
                findings.add(new Finding("ERROR", "VERSION_DIRECTORY", "version"));
            }
            if (path.length < 2 || path.length > 3) {
                findings.add(new Finding("ERROR", "UNSUPPORTED_LAYOUT", "$"));
            }
            if (info.getDependencies() != null) {
                for (int i = 0; i < info.getDependencies().size(); i++) {
                    String name = info.getDependencies().get(i);
                    String field = "dependencies[" + i + "]";
                    if (name == null || name.isBlank()) {
                        findings.add(new Finding("ERROR", "DEPENDENCY_NAME", field));
                    } else if (name.equals(info.getName()) || reaches(name, index, new HashSet<>())) {
                        findings.add(new Finding("ERROR", "DEPENDENCY_CYCLE", field));
                    } else if (index.getOrDefault(name, List.of()).size() != 1) {
                        findings.add(new Finding("UNVERIFIED", "DEPENDENCY_TARGET", field));
                    }
                }
            }
            visitVariables(raw, "", index);
        }
        var ordered = findings.stream().distinct()
                .sorted(Comparator.comparing(Finding::field).thenComparing(Finding::rule).thenComparing(Finding::severity))
                .toList();
        String service = info == null || info.getName() == null ? path[0] : info.getName();
        String version = info == null || info.getVersion() == null ? (path.length == 3 ? path[1] : "") : info.getVersion();
        return new Entry(framework, relative, service, version, ordered, List.copyOf(variables));
    }

    // Name-only edges cannot select a version. Do not join dependencies across alternate versions.
    private boolean reaches(String name, Map<String, List<OfflineServiceMetadata>> index, Set<String> visited) {
        if (!visited.add(name)) {
            return false;
        }
        var targets = index.getOrDefault(name, List.of());
        if (targets.size() != 1) {
            return false;
        }
        var target = targets.getFirst();
        if (target == this) {
            return true;
        }
        var dependencies = target.info.getDependencies();
        return dependencies != null && dependencies.stream().anyMatch(dep -> reaches(dep, index, visited));
    }

    private void visitVariables(Object value, String field, Map<String, List<OfflineServiceMetadata>> index) {
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> visitVariables(item, field.isEmpty() ? key.toString() : field + "." + key, index));
        } else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                visitVariables(list.get(i), field + "[" + i + "]", index);
            }
        } else if (value instanceof String text) {
            var matcher = VARIABLE.matcher(text);
            while (matcher.find()) {
                String variable = matcher.group(1);
                variables.add(variable);
                String[] parts = variable.split("\\.");
                if (parts.length != 3 || "ROOT".equals(parts[0])
                        || !("__host__".equals(parts[2]) || "__hostIp__".equals(parts[2]))) {
                    continue;
                }
                // ServiceInstallServiceImpl generates these two variables from the role assignment.
                var targets = parts[0].equals(info.getName()) ? List.of(this) : index.getOrDefault(parts[0], List.of());
                if (targets.size() != 1 || targets.getFirst().info.getRoles() == null) {
                    findings.add(new Finding("UNVERIFIED", "ROLE_TARGET", field));
                } else if (targets.getFirst().info.getRoles().stream().noneMatch(role -> role != null && parts[1].equals(role.getName()))) {
                    findings.add(new Finding("ERROR", "UNKNOWN_ROLE", field));
                }
            }
        }
    }

    static int exitCode(List<Entry> entries, boolean strict) {
        return strict && entries.stream().flatMap(entry -> entry.findings().stream())
                .anyMatch(f -> "ERROR".equals(f.severity())) ? 1 : 0;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 3 || !Set.of("report", "strict").contains(args[0]) || args[1].isBlank() || args[2].isBlank()) {
            err.println("Usage: OfflineServiceMetadata report|strict FRAMEWORK PHYSICAL_ROOT");
            return 2;
        }
        try {
            var entries = scan(Path.of(args[2]), args[1]);
            out.println(JSON.toJSONString(entries));
            return exitCode(entries, "strict".equals(args[0]));
        } catch (IOException | UncheckedIOException | InvalidPathException e) {
            err.println("Cannot scan service definitions: " + e.getMessage());
            return 2;
        }
    }
}
