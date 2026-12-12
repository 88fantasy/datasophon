#!/usr/bin/env python3
"""Compare a fresh UI dist with the static tree in one or both release archives."""

import argparse
import hashlib
from html.parser import HTMLParser
from pathlib import Path
import re
import sys
import tarfile
from urllib.parse import unquote, urlsplit


class EntryReferences(HTMLParser):
    def __init__(self):
        super().__init__()
        self.urls = []
        self.has_script = False

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "script" and "src" in attrs:
            self.has_script = True
            self.urls.append(attrs["src"])
        elif tag == "link" and attrs.get("rel") in ("stylesheet", "preload", "modulepreload"):
            self.urls.append(attrs.get("href"))


def digest(stream):
    sha = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        sha.update(block)
    return sha.hexdigest()


def dist_manifest(dist):
    files = {}
    for path in dist.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"symlink in dist: {path}")
        if path.is_file():
            name = path.relative_to(dist).as_posix()
            target = "static/index.html" if name == "index.html" else f"static/static/{name}"
            with path.open("rb") as stream:
                files[target] = digest(stream)

    refs = EntryReferences()
    refs.feed((dist / "index.html").read_text(encoding="utf-8"))
    refs.close()
    if not refs.has_script:
        raise ValueError("index.html: no script entry")
    for url in refs.urls:
        parts = urlsplit(url or "")
        path = unquote(parts.path)
        if (parts.scheme or parts.netloc or not path.startswith("/ddh/static/")
                or "static/" + path[len("/ddh/"):] not in files):
            raise ValueError(f"index.html: invalid or missing reference: {url}")
    return files


def archive_manifest(archive, full):
    # The full release unpacks the Manager instead of embedding a second tarball.
    layout = (r"datasophon-([^/]+)/datasophon-manager-\1" if full
              else r"datasophon-manager-([^/]+)")
    pattern = re.compile(layout + r"/(static/.+)")
    versions = set()
    files = {}
    strays = []
    with tarfile.open(archive, "r|gz") as tar:
        for member in tar:
            if member.isdir():
                continue
            match = pattern.fullmatch(member.name)
            if not match:
                # A static tree at any other level would ship without being served.
                if "static" in member.name.split("/"):
                    strays.append(member.name)
                continue
            version, name = match.groups()
            versions.add(version)
            if not member.isfile() or name in files:
                raise ValueError(f"{archive}: duplicate or non-regular file: {name}")
            with tar.extractfile(member) as stream:
                files[name] = digest(stream)
    if len(versions) != 1:
        raise ValueError(f"{archive}: missing or ambiguous Manager static layout")
    return files, versions.pop(), strays


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", required=True, type=Path)
    parser.add_argument("--manager", type=Path, help="standalone Manager tar.gz")
    parser.add_argument("--full", type=Path, help="complete release tar.gz")
    args = parser.parse_args()
    if not (args.manager or args.full):
        parser.error("specify --manager, --full or both")

    expected = dist_manifest(args.dist)
    versions = set()
    errors = []
    for archive, full in [(args.manager, False), (args.full, True)]:
        if not archive:
            continue
        actual, version, strays = archive_manifest(archive, full)
        versions.add(version)
        errors.extend(f"{archive}: unexpected: {name}" for name in strays)
        for name in sorted(expected.keys() | actual.keys()):
            if name not in actual:
                errors.append(f"{archive}: missing: {name}")
            elif name not in expected:
                errors.append(f"{archive}: unexpected: {name}")
            elif actual[name] != expected[name]:
                errors.append(f"{archive}: SHA-256 mismatch: {name}")
    if len(versions) > 1:
        errors.append(f"Manager version mismatch: {sorted(versions)}")
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    for name, sha in sorted(expected.items()):
        print(f"{sha}  {name}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, EOFError, tarfile.TarError) as exc:
        sys.exit(f"UI verification failed: {exc}")
