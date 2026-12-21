import io
import os
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from runtime_dependencies import collect, dependency_paths, services


class DependencyTest(unittest.TestCase):
    def test_extra_edge_has_its_own_parent_and_keeps_conflicts(self):
        tree = r"""example:api:jar:1
+- example:common:jar:1:compile
|  \- (example:extra:jar:1:compile - omitted for conflict with 2)
\- example:extra:jar:2:compile"""
        self.assertEqual(list(dependency_paths(tree)), [
            "example:api:jar:1 > example:common:jar:1:compile",
            "example:api:jar:1 > example:common:jar:1:compile > "
            "(example:extra:jar:1:compile - omitted for conflict with 2)",
            "example:api:jar:1 > example:extra:jar:2:compile",
        ])

    def test_missing_parent_cannot_be_silently_attached(self):
        with self.assertRaisesRegex(ValueError, "Missing parent"):
            list(dependency_paths("example:api:jar:1\n|  +- example:extra:jar:2:compile"))

    def test_inventory_without_freemarker_uses_release_packages_and_all_assemblies(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)
        Path("pom.xml").write_text("<project/>")
        packages = {"api": "datasophon-manager-1", "worker": "datasophon-worker",
                    "k8s-agent": "datasophon-k8s-agent-1"}
        for role in ("common", *packages):
            module = Path("datasophon-" + role)
            target = module / "target"
            target.mkdir(parents=True)
            (module / "pom.xml").write_text("<project/>")
            (target / "runtime-tree.txt").write_text(f"com.datasophon:{module}:jar:1\n")
            if role == "common":
                continue
            descriptor = module / ("assemble" if role == "k8s-agent" else "src/main/resources") / "assembly.xml"
            descriptor.parent.mkdir(parents=True)
            descriptor.write_text(
                "<assembly><dependencySets><dependencySet><excludes>"
                f"<exclude>example:{role}</exclude>"
                "</excludes></dependencySet></dependencySets></assembly>"
            )
            jar = io.BytesIO()
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/services/example.Service", "example.Provider")
            with tarfile.open(target / (packages[role] + ".tar.gz"), "w:gz") as archive:
                member = tarfile.TarInfo("release/lib/datasophon-common-1.jar")
                member.size = jar.tell()
                jar.seek(0)
                archive.addfile(member, jar)

        agent = Path("datasophon-k8s-agent/target")
        (agent / "datasophon-k8s-agent-docker.tar.gz").touch()
        report = Path("report")
        with patch("runtime_dependencies.subprocess.check_output", return_value="fixture\n"):
            collect(report)
            self.assertEqual((report / "commit.txt").read_text(), "fixture\n")
            self.assertFalse((report / "probes.tsv").exists())
            rows = (report / "exclusions.tsv").read_text().splitlines()
            self.assertEqual(sorted(row.split("\t")[-1] for row in rows),
                             ["example:api", "example:k8s-agent", "example:worker"])
            self.assertIn("example.Provider", (report / "k8s-agent.spi").read_text())
            (agent / "datasophon-k8s-agent-1.tar.gz").unlink()
            with self.assertRaisesRegex(FileNotFoundError, "datasophon-k8s-agent-1.tar.gz"):
                collect(Path("docker-only"))
            self.assertFalse(Path("docker-only/commit.txt").exists())

    def test_invalid_spi_identifies_jar_and_descriptor(self):
        with tempfile.TemporaryDirectory() as tmp:
            jar = Path(tmp) / "broken.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/services/example.Service", b"bad\xff")
            with self.assertRaisesRegex(ValueError, "broken.jar.*META-INF/services/example.Service"):
                list(services(jar))

    def test_spi_only_jar_changes_runtime_discovery_without_any_client_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            (work / "OnlySpi.java").write_text("""
public class OnlySpi implements java.util.function.Supplier<String> {
    public String get() { return "discovered"; }
}""", encoding="utf-8")
            (work / "App.java").write_text("""
public class App {
    public static void main(String[] args) {
        System.out.print(java.util.ServiceLoader.load(java.util.function.Supplier.class)
                .findFirst().map(s -> s.get().toString()).orElse("absent"));
    }
}""", encoding="utf-8")
            jdk = Path(os.environ["JAVA_HOME"]) / "bin"
            subprocess.run([jdk / "javac", "App.java", "OnlySpi.java"], cwd=work, check=True)
            jar = work / "fixture.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.write(work / "OnlySpi.class", "OnlySpi.class")
                archive.writestr("META-INF/services/java.util.function.Supplier", "# fixture\nOnlySpi # provider\n")
            self.assertEqual(list(services(jar)), ["fixture.jar\tjava.util.function.Supplier\tOnlySpi"])
            with zipfile.ZipFile(work / "app.jar", "w") as archive:
                archive.write(work / "App.class", "App.class")
            for cp, expected in [("app.jar", "absent"), ("app.jar" + os.pathsep + jar.name, "discovered")]:
                output = subprocess.check_output([jdk / "java", "-cp", cp, "App"], cwd=work, text=True)
                self.assertEqual(output, expected)


if __name__ == "__main__":
    unittest.main()
