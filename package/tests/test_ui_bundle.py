import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile


SCRIPT = Path(__file__).resolve().parents[1] / "ui_bundle.py"


class UiBundleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.dist = self.root / "dist"
        self.archive = self.root / "ui.zip"
        self.target = self.root / "target/ui"
        (self.dist / "pages").mkdir(parents=True)
        (self.dist / "index.html").write_bytes(b'<script src="/ddh/static/app.js"></script>')
        (self.dist / "app.js").write_bytes(b'import("./pages/lazy.js")')
        (self.dist / "pages/lazy.js").write_bytes(b"render()")
        self.invoke("pack", "1.2", self.dist, self.archive)
        self.sha = (self.root / "ui.zip.sha256").read_text().strip()

    def invoke(self, *args, error=None):
        result = subprocess.run([sys.executable, "-B", SCRIPT, *args], cwd=self.root,
                                capture_output=True, text=True)
        if error:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(error, result.stderr)
        else:
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_checksum_appends_to_full_archive_name(self):
        archive = self.root / "ui-3.0-SNAPSHOT"
        self.invoke("pack", "3.0-SNAPSHOT", self.dist, archive)
        checksum = self.root / "ui-3.0-SNAPSHOT.sha256"
        self.assertTrue(checksum.is_file())
        self.assertEqual(checksum.read_text(), hashlib.sha256(archive.read_bytes()).hexdigest() + "\n")
        self.assertFalse((self.root / "ui-3.zip.sha256").exists())

    def test_stage_accepts_uppercase_checksum_with_surrounding_whitespace(self):
        self.invoke("stage", "1.2", self.archive, f" \t{self.sha.upper()}\r\n", self.target.parent)
        self.assertEqual((self.target / "static/pages/lazy.js").read_bytes(), b"render()")

    def test_replaces_previous_stage_and_preserves_nested_assets(self):
        self.assertEqual(self.sha, hashlib.sha256(self.archive.read_bytes()).hexdigest())
        self.target.mkdir(parents=True)
        (self.target / "old.js").touch()
        self.invoke("stage", "1.2", self.archive, self.sha, self.target.parent)
        self.assertEqual({p.relative_to(self.target).as_posix(): p.read_bytes()
                          for p in self.target.rglob("*") if p.is_file()}, {
            "index.html": (self.dist / "index.html").read_bytes(),
            "static/app.js": (self.dist / "app.js").read_bytes(),
            "static/pages/lazy.js": b"render()",
        })

    def test_missing_version_and_checksum_errors_never_use_old_static(self):
        (self.root / "static").mkdir()
        (self.root / "static/index.html").touch()
        for version, archive, sha, error in [
            ("1.2", self.root / "absent.zip", self.sha, "ui.archive"),
            ("2.0", self.archive, self.sha, "version mismatch"),
            ("1.2", self.archive, "", "ui.sha256"),
            ("1.2", self.archive, " \n", "ui.sha256"),
            ("1.2", self.archive, self.sha[:32] + " " + self.sha[32:], "ui.sha256"),
            ("1.2", self.archive, "G" * 64, "ui.sha256"),
            ("1.2", self.archive, " " + "A" * 64 + "\n", "SHA-256 mismatch"),
            ("1.2", self.archive, "0" * 64, "SHA-256 mismatch"),
        ]:
            with self.subTest(error=error):
                self.invoke("stage", version, archive, sha, self.target.parent, error=error)
                self.assertFalse(self.target.exists())

    def test_missing_entry_reference_is_rejected_by_producer(self):
        (self.dist / "app.js").unlink()
        self.invoke("pack", "1.2", self.dist, self.root / "missing.zip", error="missing reference")

    def test_invalid_paths_fail_even_with_matching_digest(self):
        with ZipFile(self.archive, "a") as bundle:
            bundle.writestr("dist/../../escaped.js", b"bad")
        sha = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        self.invoke("stage", "1.2", self.archive, sha, self.target.parent, error="invalid UI path")
        self.assertFalse((self.target.parent / "escaped.js").exists())
        self.assertFalse(self.target.exists())


if __name__ == "__main__":
    unittest.main()
