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

import com.datasophon.api.service.ddl.MetadataDiagnostic.Rejected;
import com.datasophon.api.service.ddl.PhysicalDdlChecks.Template;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;

import lombok.extern.slf4j.Slf4j;

/** Scan one framework at a time. Only the exact checked content can be activated. */
@Component
@Slf4j
public final class PhysicalDdlValidation {

    // Reject duplicate keys and trailing documents before binding the typed service model.
    private static final ObjectReader DDL_READER = JacksonUtils.getInstance().readerForMapOf(Object.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final boolean report;

    public PhysicalDdlValidation(@Value("${datasophon.meta.validation.mode:enforce}") String mode) {
        report = "report".equalsIgnoreCase(mode);
    }

    public List<Candidate> scan(MetaStorage storage, List<ServiceMetaItem> items) {
        List<Candidate> candidates = new ArrayList<>();
        for (var item : items) {
            var candidate = new Candidate(item);
            candidates.add(candidate);
            String snapshot;
            try {
                snapshot = storage.getServiceDdL(candidate.item());
            } catch (FileNotFoundException missing) {
                candidate.error("DDL_MISSING", "$");
                continue;
            } catch (RuntimeException failure) {
                candidate.error("DDL_READ_FAILED", "$");
                continue;
            }
            candidate.remote(snapshot, storage);
        }
        return check(candidates);
    }

    public Candidate remote(ServiceMetaItem item, String snapshot, MetaStorage storage) {
        var candidate = new Candidate(item);
        candidate.remote(snapshot, storage);
        return check(List.of(candidate)).getFirst();
    }

    /** For an inline definition (including edits) the DDL itself is supplied by the caller. */
    public Candidate supplied(ServiceMetaItem item, String snapshot, Supplier<MetaStorage> storage) {
        var candidate = new Candidate(item);
        candidate.parse(snapshot, name -> candidate.probe(storage, name));
        return check(List.of(candidate)).getFirst();
    }

    /** Third-party imports stage files locally before uploading them to storage. */
    public List<Candidate> local(String framework, Map<String, String> definitions, Path services, Path sharedTemplates) {
        List<Candidate> candidates = new ArrayList<>();
        definitions.forEach((service, ddl) -> {
            var item = new ServiceMetaItem();
            item.setFramework(framework);
            item.setServiceName(service);
            item.setType(MetaStorage.PHYSICAL);
            var candidate = new Candidate(item);
            var local = PhysicalDdlChecks.localTemplates(services.resolve(service).resolve("templates"));
            var shared = PhysicalDdlChecks.localTemplates(sharedTemplates);
            candidate.parse(ddl, name -> {
                Template status = local.apply(name);
                return status == Template.MISSING ? shared.apply(name) : status;
            });
            candidates.add(candidate);
        });
        return check(candidates);
    }

    private List<Candidate> check(List<Candidate> candidates) {
        var frameworks = candidates.stream().filter(c -> c.input != null)
                .collect(Collectors.groupingBy(c -> c.item.getFramework()));
        frameworks.forEach((framework, group) -> {
            var index = OfflineServiceMetadata.index(group.stream().map(c -> c.input).toList());
            group.stream().collect(Collectors.groupingBy(c -> c.item.getServiceName(),
                    Collectors.mapping(c -> c.input, Collectors.toList())))
                    .values().forEach(OfflineServiceMetadata::markDuplicateVersions);
            for (var candidate : group) {
                try {
                    var entry = candidate.input.check(framework, index);
                    for (var finding : entry.findings()) {
                        String rule = finding.rule();
                        boolean mandatory = switch (rule) {
                            case "SERVICE_DIRECTORY", "VERSION_DIRECTORY", "DUPLICATE_SERVICE_VERSION",
                                    "UNSUPPORTED_LAYOUT", "TEMPLATE_READ_FAILED", "EMPTY_TEMPLATE", "INVALID_DDL" ->
                                true;
                            case "REQUIRED" -> finding.field().equals("arch") || finding.field().startsWith("arch.");
                            default -> false;
                        };
                        boolean blocking = "ERROR".equals(finding.severity()) && (!report || mandatory);
                        candidate.add(finding.severity(), rule, finding.field(), blocking);
                    }
                } catch (RuntimeException malformed) {
                    candidate.error("INVALID_DDL", "$");
                } finally {
                    candidate.input = null;
                }
            }
        });
        for (var candidate : candidates) {
            candidate.diagnostics.forEach(d -> log.warn("Physical DDL {} blocking={} {}", d.severity(), d.blocking(), d.message()));
        }
        return candidates;
    }

    public static final class Candidate {
        private final ServiceMetaItem item;
        private final List<MetadataDiagnostic> diagnostics = new ArrayList<>();
        private final Map<String, String> templates = new LinkedHashMap<>();
        private String version;
        private String snapshot;
        private OfflineServiceMetadata input;
        private MetaStorage source;

        private Candidate(ServiceMetaItem item) {
            this.item = copy(item);
            String path = item.getVersionPath();
            version = path == null ? null : path.substring(path.lastIndexOf('/') + 1);
        }

        private static ServiceMetaItem copy(ServiceMetaItem original) {
            var item = new ServiceMetaItem();
            item.setType(original.getType());
            item.setFramework(original.getFramework());
            item.setServiceName(original.getServiceName());
            item.setVersionPath(original.getVersionPath());
            return item;
        }

        private void remote(String ddl, MetaStorage storage) {
            source = Objects.requireNonNull(storage);
            parse(ddl, name -> probe(() -> storage, name));
        }

        private void parse(String ddl, Function<String, Template> probe) {
            snapshot = ddl;
            if (item.getFramework() == null || item.getFramework().isBlank()) {
                error("REQUIRED", "framework");
                return;
            }
            if (ddl == null || ddl.isBlank()) {
                error("EMPTY_DDL", "$");
                return;
            }
            Map<String, Object> raw;
            try {
                raw = DDL_READER.readValue(ddl);
            } catch (IOException | RuntimeException malformed) {
                raw = null;
            }
            if (raw == null) {
                error("INVALID_JSON", "$");
                return;
            }
            if (!(raw.get("version") instanceof String declared) || declared.isBlank()) {
                error("REQUIRED", "version");
                return;
            }
            version = declared;
            if (!(raw.get("name") instanceof String name) || name.isBlank()) {
                error("REQUIRED", "name");
                return;
            }
            if (source == null && (item.getServiceName() == null || item.getServiceName().isBlank())) {
                item.setServiceName(name);
            }
            if (!name.equals(item.getServiceName())) {
                error("SERVICE_DIRECTORY", "name");
                return;
            }
            String path;
            try {
                path = ServiceMetaItem.normalizeVersionPath(item.getVersionPath());
            } catch (IllegalArgumentException invalid) {
                error("UNSUPPORTED_LAYOUT", "version");
                return;
            }
            // Nexus accepts both <version>/ and versions/<version>/.
            String directory = path.isEmpty() ? "" : path.substring(path.lastIndexOf('/') + 1) + "/";
            input = new OfflineServiceMetadata(name + "/" + directory + Constants.SERVICE_DDL, raw, probe);
            if (!ServiceUpgradePolicy.validDeclaredTimeouts(raw)) {
                error("MIGRATION_TIMEOUT", "migrationTimeoutSeconds");
            }
        }

        private Template probe(Supplier<MetaStorage> storage, String name) {
            if (name.startsWith("/") || name.contains("\\") || name.contains("%") || name.contains("?") || name.contains("#")
                    || name.chars().anyMatch(Character::isISOControl) || List.of(name.split("/")).contains("..")) {
                return Template.INVALID;
            }
            if (templates.containsKey(name)) {
                return Template.PRESENT;
            }
            try {
                String digest = templateDigest(storage.get(), name);
                if (digest == null) {
                    return Template.EMPTY;
                }
                templates.put(name, digest);
                return Template.PRESENT;
            } catch (FileNotFoundException missing) {
                return Template.MISSING;
            } catch (IOException | RuntimeException failure) {
                return Template.READ_FAILED;
            }
        }

        private String templateDigest(MetaStorage storage, String name) throws IOException {
            String content = storage.getResourceAsString(item(), "templates/" + name, true);
            return content == null || content.isBlank() ? null : Sha256Utils.sha256Hex(content);
        }

        private void add(String severity, String rule, String field, boolean blocking) {
            diagnostics.add(MetadataDiagnostic.of(item, version, severity, rule, field, blocking));
        }

        private void error(String rule, String field) {
            add("ERROR", rule, field, true);
        }

        public List<MetadataDiagnostic> diagnostics() {
            return List.copyOf(diagnostics);
        }

        public ServiceMetaItem item() {
            return copy(item);
        }

        public String snapshot() {
            return snapshot;
        }

        public MetadataDiagnostic failure(String rule, String field) {
            return MetadataDiagnostic.of(item, version, "ERROR", rule, field, true);
        }

        public Rejected reject(String rule, String field) {
            return new Rejected(failure(rule, field));
        }

        public void requireValid() {
            for (var diagnostic : diagnostics) {
                if (diagnostic.blocking()) {
                    throw new Rejected(diagnostic);
                }
            }
        }

        /** Called under the service mutex, after the definition row lock and before the first write. */
        public void verifySnapshot() {
            if (source == null) {
                return;
            }
            for (var template : templates.entrySet()) {
                String actual;
                try {
                    actual = templateDigest(source, template.getKey());
                } catch (FileNotFoundException missing) {
                    throw reject("TEMPLATE_CHANGED", "configWriter.generators");
                } catch (IOException | RuntimeException failure) {
                    throw reject("TEMPLATE_READ_FAILED", "configWriter.generators");
                }
                if (!Objects.equals(template.getValue(), actual)) {
                    throw reject("TEMPLATE_CHANGED", "configWriter.generators");
                }
            }
            String actual;
            try {
                actual = source.getServiceDdL(item());
            } catch (FileNotFoundException missing) {
                throw reject("SNAPSHOT_DELETED", "$");
            } catch (RuntimeException failure) {
                throw reject("DDL_READ_FAILED", "$");
            }
            if (!snapshot.equals(actual)) {
                throw reject("SNAPSHOT_CHANGED", "$");
            }
        }
    }
}
