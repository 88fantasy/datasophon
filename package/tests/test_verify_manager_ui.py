import hashlib
import io
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest


CHECK = Path(__file__).resolve().parents[1] / "verify_manager_ui.py"
MANAGER = "datasophon-manager-3.0-SNAPSHOT"
FULL = "datasophon-3.0-SNAPSHOT/" + MANAGER


class VerifyManagerUiTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.dist = self.root / "dist"
        self.dist.mkdir()
        self.files = {
            "index.html": b'<script src="/ddh/static/main.js?v=1"></script>'
                          b'<link rel="stylesheet" href="/ddh/static/style.css">',
            "static/main.js": b'import("./pages/lazy.js")',
            "static/pages/lazy.js": b"render()",
            "static/style.css": b"body {}",
        }
        for name, data in self.files.items():
            path = self.dist / name.removeprefix("static/")
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(data)

    def archive(self, prefix, files, extra=()):
        path = self.root / ("manager.tar.gz" if prefix == MANAGER else "full.tar.gz")
        with tarfile.open(path, "w:gz") as tar:
            entries = [(f"{prefix}/static/{name}", data) for name, data in files.items()]
            for name, data in [*entries, *((name, b"old") for name in extra)]:
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                tar.addfile(entry, io.BytesIO(data))
        return str(path)

    def run_check(self, *args):
        return subprocess.run(
            [sys.executable, str(CHECK), "--dist", str(self.dist), *args],
            capture_output=True, text=True,
        )

    def test_both_archives_and_sorted_manifest(self):
        result = self.run_check("--manager", self.archive(MANAGER, self.files),
                                "--full", self.archive(FULL, self.files))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(result.stdout.splitlines(), [
            f"{hashlib.sha256(data).hexdigest()}  static/{name}"
            for name, data in sorted(self.files.items())
        ])

    def test_each_layout_rejects_single_file_regressions(self):
        for flag, prefix in [("--manager", MANAGER), ("--full", FULL)]:
            for name, data, error in [
                ("static/pages/lazy.js", None, "missing"),
                ("index.html", b"old", "mismatch"),
                ("static/main.js", b"corrupted", "mismatch"),
                ("static/obsolete.js", b"old", "unexpected"),
            ]:
                with self.subTest(flag=flag, name=name):
                    files = self.files.copy()
                    if data is None:
                        del files[name]
                    else:
                        files[name] = data
                    result = self.run_check(flag, self.archive(prefix, files))
                    self.assertEqual(1, result.returncode)
                    self.assertIn(f"{error}: static/{name}", result.stderr)
                    self.assertEqual("", result.stdout)

    def test_matching_but_broken_entry_is_rejected(self):
        for src in ["/ddh/main.js", "/ddh/static/missing.js", "/ddh/static/../main.js"]:
            with self.subTest(src=src):
                self.files["index.html"] = f'<script src="{src}"></script>'.encode()
                (self.dist / "index.html").write_bytes(self.files["index.html"])
                result = self.run_check("--manager", self.archive(MANAGER, self.files))
                self.assertEqual(1, result.returncode)
                self.assertIn(src, result.stderr)

    def test_mixed_versions_are_not_accepted(self):
        result = self.run_check("--manager", self.archive(MANAGER, self.files),
                                "--full", self.archive(FULL.replace("3.0", "3.1"), self.files))
        self.assertEqual(1, result.returncode)
        self.assertIn("version mismatch", result.stderr)

    def test_static_files_outside_manager_root_are_rejected(self):
        for flag, prefix, stray in [
            ("--manager", MANAGER, MANAGER + "/lib/static/old.js"),
            ("--full", FULL, "datasophon-3.0-SNAPSHOT/static/static/old.js"),
            ("--full", FULL, "datasophon-3.0-SNAPSHOT/datasophon-manager-2.9/static/old.js"),
        ]:
            with self.subTest(flag=flag, stray=stray):
                result = self.run_check(flag, self.archive(prefix, self.files, [stray]))
                self.assertEqual(1, result.returncode)
                self.assertIn(f"unexpected: {stray}", result.stderr)
                self.assertEqual("", result.stdout)

    def test_wrong_layout_is_not_accepted(self):
        result = self.run_check("--full", self.archive(MANAGER, self.files))
        self.assertEqual(1, result.returncode)
        self.assertIn("layout", result.stderr)
