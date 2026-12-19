"""Local process and PID checks. Stub only flock on hosts without util-linux."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

META = Path(__file__).parent / 'raw/meta/datacluster-physical/OTELCOLLECTOR'


class CollectorStatus(unittest.TestCase):
    def test_control(self):
        for version in ('0.156.0', '0.157.0'):
            with self.subTest(version=version), tempfile.TemporaryDirectory() as temp:
                src = META if version == "0.156.0" else META / version
                root = Path(temp).resolve()
                script = root / 'control.sh'
                shutil.copyfile(src / 'script/control.sh', script)
                self.assertIn(hashlib.md5(script.read_bytes()).hexdigest(),
                              (src / 'service_ddl.json').read_text())
                subprocess.run(['dash', '-n', script], check=True)
                env = dict(os.environ, PATH=str(root) + ':' + os.environ['PATH'])
                if not shutil.which('flock'):
                    (root / 'flock').write_text('#!/bin/sh\nexit 0\n')
                    (root / 'flock').chmod(0o700)

                def check(expected):
                    rc = subprocess.run(['dash', script, 'status'], cwd=root, env=env,
                                        capture_output=True, timeout=5)
                    self.assertEqual(rc.returncode, expected, rc.stderr)

                check(3)
                pid = root / 'pid/otelcol.pid'
                for invalid in ('bad', '0', '99999999999999999999999'):
                    pid.write_text(invalid)
                    check(4)
                pid.write_text(str(os.getpid()))
                check(4)
                binary = root / 'otelcol-contrib'
                binary.symlink_to('/bin/sleep')
                with subprocess.Popen([binary, '30']) as running:
                    try:
                        pid.write_text(str(running.pid))
                        check(0)
                        pid.unlink()
                        check(4)
                    finally:
                        running.terminate()
                check(3)
                (root / 'ps').write_text('#!/bin/sh\nexit 3\n')
                (root / 'ps').chmod(0o700)
                check(4)


if __name__ == '__main__':
    unittest.main()
