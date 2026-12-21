"""Build a versioned UI archive or stage a pinned archive for Manager assembly."""

import argparse
from pathlib import Path
import re
import shutil
import sys
import tempfile
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED

from verify_manager_ui import digest, dist_manifest


def pack(version, dist, archive):
    dist_manifest(dist)
    archive.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as bundle:
        bundle.writestr("VERSION", version)
        for path in sorted(dist.rglob("*")):
            if path.is_file():
                bundle.write(path, "dist/" + path.relative_to(dist).as_posix())
    with archive.open("rb") as stream:
        sha = digest(stream)
    archive.with_name(archive.name + ".sha256").write_text(sha + "\n", encoding="ascii")
    print(f"UI {version}: {archive} SHA-256 {sha}")


def stage(version, archive, expected, build_dir):
    if not archive.is_absolute() or not archive.is_file():
        raise ValueError("set -Dui.archive to an existing absolute UI ZIP path")
    expected = expected.strip().lower()
    if not re.fullmatch("[0-9a-f]{64}", expected):
        raise ValueError("set -Dui.sha256 to the UI build's SHA-256")

    target = build_dir / "ui"
    build_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=build_dir) as temp:
        dist = Path(temp) / "dist"
        with archive.open("rb") as stream:
            if digest(stream) != expected:
                raise ValueError("UI SHA-256 mismatch")
            with ZipFile(stream) as bundle:
                if bundle.namelist().count("VERSION") != 1 or bundle.read("VERSION") != version.encode():
                    raise ValueError(f"UI version mismatch: expected {version}")
                for entry in bundle.infolist():
                    name = entry.filename
                    if name == "VERSION":
                        continue
                    if (not name.startswith("dist/") or "\\" in name or ":" in name
                            or any(part in ("", ".", "..") for part in name.split("/"))):
                        raise ValueError(f"invalid UI path: {name}")
                    path = Path(temp) / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    with bundle.open(entry) as src, path.open("xb") as dest:
                        shutil.copyfileobj(src, dest)

        files = dist_manifest(dist)
        # Only the SPA entry lives beside static/. All other paths use /ddh/static/.
        ready = Path(temp) / "ready"
        ready.mkdir()
        (dist / "index.html").rename(ready / "index.html")
        dist.rename(ready / "static")
        if target.exists():
            shutil.rmtree(target)
        ready.rename(target)
        print(f"Verified UI {version}: {len(files)} files, SHA-256 {expected}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    producer = commands.add_parser("pack")
    producer.add_argument("version")
    producer.add_argument("dist", type=Path)
    producer.add_argument("archive", type=Path)
    producer.set_defaults(action=pack)
    consumer = commands.add_parser("stage")
    consumer.add_argument("version")
    consumer.add_argument("archive", type=Path)
    consumer.add_argument("expected")
    consumer.add_argument("build_dir", type=Path)
    consumer.set_defaults(action=stage)
    args = vars(parser.parse_args())
    action = args.pop("action")
    action(**args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, BadZipFile) as exc:
        sys.exit(f"UI bundle failed: {exc}")
