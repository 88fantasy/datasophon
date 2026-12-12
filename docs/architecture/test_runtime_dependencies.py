import os
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from runtime_dependencies import dependency_paths, services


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
