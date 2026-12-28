package com.datasophon.worker.strategy;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.LINK;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.RestartProcess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Linux evidence for the single, versioned Collector. No launcher or shell is run during inspection. */
public final class OtelRestartProbe {
    private final Path root;
    private final Path proc;

    public OtelRestartProbe(Path root, Path proc) {
        this.root = root.toAbsolutePath().normalize();
        this.proc = proc;
    }

    public boolean supported() {
        return "Linux".equals(System.getProperty("os.name")) && Set.of("x86_64", "amd64").contains(System.getProperty("os.arch"))
                && Files.isDirectory(proc);
    }

    public record Identity(String boot, long pid, long ticks, String owner) {
        public RestartProcess message() {
            return RestartProcess.newBuilder().setBootId(boot).setPid(pid).setStartTicks(ticks).setOwnerDigest(owner).build();
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException("Collector process evidence unavailable");
        }
    }

    private Path target() throws IOException {
        Path home = root.toRealPath().resolve(DIRECTORY);
        require(Files.isDirectory(home, NOFOLLOW_LINKS) && Files.isSymbolicLink(root.resolve(LINK))
                && root.resolve(LINK).toRealPath().equals(home) && Files.isDirectory(home.resolve("pid"), NOFOLLOW_LINKS)
                && Files.isDirectory(home.resolve("config"), NOFOLLOW_LINKS));
        return home;
    }

    private String boot() throws IOException {
        String id = Files.readString(proc.resolve("sys/kernel/random/boot_id")).trim();
        require(UUID.fromString(id).toString().equals(id));
        return id;
    }

    private static long ticks(Path process) throws IOException {
        Long value = LinuxProcUtils.Stat.parse(Files.readString(process.resolve("stat"))).startTimeTicks();
        require(value != null && value > 0);
        return value;
    }

    private static long pid(Path file) throws IOException {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= 32);
        Long pid = LinuxProcUtils.parsePid(Files.readString(file).trim());
        require(pid != null && pid > 1 && pid <= Integer.MAX_VALUE);
        return pid;
    }

    public Identity snapshot() throws IOException {
        String boot = boot();
        Path home = target();
        Path file = home.resolve("pid/otelcol.pid");
        long pid = pid(file);
        Path process = proc.resolve(Long.toString(pid));
        long started = ticks(process);
        Path binary = home.resolve("otelcol-contrib");
        var key = Files.readAttributes(binary, BasicFileAttributes.class, NOFOLLOW_LINKS);
        var exe = LinuxProcUtils.executable(process);
        var args = LinuxProcUtils.arguments(process);
        String config = "--config=" + home.resolve("config/otelcol.yaml");
        require(!exe.deleted() && exe.path().equals(binary) && key.isRegularFile() && key.fileKey() != null && Files.isExecutable(binary)
                && Files.isSameFile(process.resolve("exe"), binary) && args.equals(List.of(binary.toString(), config)));
        require(started == ticks(process) && pid == pid(file) && home.equals(target()) && boot.equals(boot()));
        return new Identity(boot, pid, started, Sha256Utils.sha256Hex(binary + "\n" + key.fileKey() + "\n" + config));
    }

    public boolean exited(Identity original) throws IOException {
        require(boot().equals(original.boot()));
        Path process = proc.resolve(Long.toString(original.pid()));
        if (Files.notExists(process, NOFOLLOW_LINKS)) {
            return LinuxProcUtils.liveHandle(original.pid()).isEmpty();
        }
        return ticks(process) > original.ticks();
    }

    public boolean stopped(Identity original) throws IOException {
        Path home = target();
        if (!exited(original) || !Files.notExists(home.resolve("pid/otelcol.pid"), NOFOLLOW_LINKS)) {
            return false;
        }
        // A missing PID file does not rule out a Collector started outside this operation.
        for (var entry : LinuxProcUtils.processes(proc)) {
            try {
                if (LinuxProcUtils.arguments(entry.directory()).contains(home.resolve("otelcol-contrib").toString())) {
                    return false;
                }
            } catch (NoSuchFileException gone) {
                if (entry.alive()) {
                    throw gone;
                }
            }
        }
        return true;
    }

    public String configuration() throws IOException {
        Path config = target().resolve("config");
        return Sha256Utils.sha256Hex(digest(config.resolve("otelcol.yaml")) + digest(config.resolve("otelcol.env")));
    }

    private static String digest(Path file) throws IOException {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS));
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            return Sha256Utils.sha256Hex(input);
        }
    }

    // Only the built-in pull reader is supported. Never accept a probe URL from the caller.
    private int metricsPort() throws IOException {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object current;
        try (var input = Files.newInputStream(target().resolve("config/otelcol.yaml"), NOFOLLOW_LINKS)) {
            current = new Yaml(new SafeConstructor(options)).load(input);
        }
        for (String key : List.of("service", "telemetry", "metrics", "readers", "pull", "exporter", "prometheus", "port")) {
            if (current instanceof List<?> list && list.size() == 1) {
                current = list.getFirst();
            }
            require(current instanceof Map<?, ?>);
            current = ((Map<?, ?>) current).get(key);
        }
        int port = Integer.parseInt(String.valueOf(current));
        require(port > 0 && port <= 65535);
        return port;
    }

    private boolean ownsListener(long pid, int port) throws IOException {
        Path process = proc.resolve(Long.toString(pid));
        Set<String> listeners = new HashSet<>();
        for (String table : List.of("tcp", "tcp6")) {
            Path file = process.resolve("net").resolve(table);
            if (table.equals("tcp6") && Files.notExists(file)) {
                continue;
            }
            try (var lines = Files.lines(file)) {
                lines.map(line -> line.trim().split("\\s+"))
                        .filter(fields -> fields.length > 9 && "0A".equals(fields[3]) && fields[1].endsWith(":%04X".formatted(port)))
                        .forEach(fields -> listeners.add("socket:[" + fields[9] + "]"));
            }
        }
        if (listeners.size() != 1) {
            return false;
        }
        try (var fds = Files.newDirectoryStream(process.resolve("fd"))) {
            for (Path fd : fds) {
                try {
                    if (listeners.contains(Files.readSymbolicLink(fd).toString())) {
                        return true;
                    }
                } catch (NoSuchFileException closed) {
                    // A transient, unrelated descriptor may have closed.
                }
            }
        }
        return false;
    }

    private static final Pattern UPTIME = Pattern.compile("(?m)^otelcol_process_uptime(?:_seconds)?(?:_total)?(?:\\{[^\\r\\n]*})?\\s+([^\\s]+)");

    public boolean ready(Identity process) {
        try {
            int port = metricsPort();
            if (!ownsListener(process.pid(), port)) {
                return false;
            }
            var request = JdkHttpClients.request("http://127.0.0.1:" + port + "/metrics", 1500).GET().build();
            try (var response = JdkHttpClients.send(request, 1500)) {
                response.requireStatus(200);
                var metric = UPTIME.matcher(new String(response.body().readNBytes(1024 * 1024), StandardCharsets.UTF_8));
                if (!metric.find()) {
                    return false;
                }
                double uptime = Double.parseDouble(metric.group(1));
                return Double.isFinite(uptime) && uptime > 0 && process.equals(snapshot()) && ownsListener(process.pid(), port);
            }
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }
}
