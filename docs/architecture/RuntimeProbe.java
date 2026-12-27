import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.utils.PasswordSupport;
import com.datasophon.k8sagent.DatasophonK8sAgentApplication;
import com.datasophon.worker.utils.FreemakerUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.sql.Driver;
import java.util.Base64;
import java.util.List;
import java.util.ServiceLoader;
import java.util.UUID;

import org.springframework.boot.SpringApplication;

import cn.hutool.core.util.ServiceLoaderUtil;
import freemarker.template.Configuration;
import freemarker.template.Template;

/** Run in a separate JVM for each distribution. Never invoke the Master or Worker main methods. */
public class RuntimeProbe {
    public static void main(String[] args) throws Exception {
        String entry = switch (args[0]) {
            case "api" -> "com.datasophon.api.DataSophonApplicationServer";
            case "worker" -> "com.datasophon.worker.WorkerApplicationServer";
            case "k8s-agent" -> "com.datasophon.k8sagent.DatasophonK8sAgentApplication";
            default -> throw new IllegalArgumentException(args[0]);
        };
        Class.forName(entry, false, RuntimeProbe.class.getClassLoader()).getMethod("main", String[].class);
        System.out.println("probe entry=" + entry);
        requireProvider(PackageStorage.class, "com.datasophon.common.storage.impl.NexusPackageStorage");
        requireProvider(Driver.class, "com.mysql.cj.jdbc.Driver");
        requireProvider(Provider.class, "org.bouncycastle.jce.provider.BouncyCastleProvider");
        String sample = UUID.randomUUID().toString();
        String encrypted = PasswordSupport.encryptDbPassword(sample);
        if (sample.equals(encrypted) || !sample.equals(PasswordSupport.decryptDbPassword(encrypted))) {
            throw new AssertionError("SM4 round trip failed");
        }
        System.out.println("probe sm4=ok");
        probeTemplateEngine();
        if (args[0].equals("worker")) {
            Worker.render();
        } else if (args[0].equals("k8s-agent")) {
            Agent.start();
        }
    }

    private static void probeTemplateEngine() {
        try {
            // Older distributions included the optional template SPI in hutool-all.
            Class<?> type = Class.forName("cn.hutool.extra.template.TemplateEngine");
            Object engine = ServiceLoaderUtil.loadFirstAvailable(type);
            System.out.println("probe hutool-template=" + (engine == null ? "unavailable" : engine.getClass().getName()));
        } catch (ClassNotFoundException e) {
            System.out.println("probe hutool-template=not-packaged");
        }
    }

    private static void requireProvider(Class<?> service, String expected) {
        List<String> providers = ServiceLoader.load(service).stream()
                .map(provider -> provider.type().getName()).sorted().toList();
        if (!providers.contains(expected)) {
            throw new AssertionError("Missing " + expected + " in " + providers);
        }
        System.out.println("probe " + service.getName() + "=" + providers);
    }

    // Keep consumer-specific classes out of the other distributions' linkage paths.
    static class Worker {
        static void render() throws Exception {
            var template = new Template("fixture", "count=${itemList?size}", new Configuration(Configuration.VERSION_2_3_30));
            String result = FreemakerUtils.renderDefaultConfigFormat(template, List.of());
            if (!"count=0".equals(result)) {
                throw new AssertionError(result);
            }
            System.out.println("probe worker-template=" + result);
        }
    }

    static class Agent {
        static void start() throws Exception {
            var key = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();
            Files.createDirectories(Path.of("conf"));
            Files.writeString(Path.of("conf", "api.properties"), "k8s.agent.auth.enabled=true\n"
                    + "k8s.agent.auth.public.key=" + Base64.getEncoder().encodeToString(key.getEncoded()),
                    StandardOpenOption.CREATE_NEW);
            try (
                    var context = SpringApplication.run(DatasophonK8sAgentApplication.class,
                            "--server.address=127.0.0.1", "--server.port=0", "--spring.main.banner-mode=off")) {
                if (!context.isActive() || !context.containsBean("healthController")) {
                    throw new AssertionError("Missing K8s Agent health controller");
                }
                System.out.println("probe agent=started");
            }
        }
    }
}
