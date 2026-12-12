#!/usr/bin/env python3
"""Collect the runtime trees and probe the lib/ classpath of freshly built distributions."""
import argparse
import os
import re
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

CONSUMERS = ("api", "worker", "k8s-agent")
PROBE = Path(__file__).with_name("RuntimeProbe.java").resolve()


def dependency_paths(tree):
    """Keep the plugin's selected and omitted edges distinct, including managed version notes."""
    root, *edges = tree.splitlines()
    parents = [root]
    for edge in edges:
        match = re.fullmatch(r"((?:[| ]  )*)[+\\]- (.+)", edge)
        if not match:
            raise ValueError(f"Unknown Maven tree format: {edge}")
        depth = len(match[1]) // 3 + 1
        if depth > len(parents):
            raise ValueError(f"Missing parent: {edge}")
        parents[depth:] = [match[2]]
        yield " > ".join(parents)


def exclusions(pom):
    root = ET.parse(pom).getroot()
    for dep in root.findall(".//{*}dependency"):
        name = dep.findtext("{*}groupId") + ":" + dep.findtext("{*}artifactId")
        for excluded in dep.findall("{*}exclusions/{*}exclusion"):
            yield f"{pom}\t{name}\t{excluded.findtext('{*}groupId')}:{excluded.findtext('{*}artifactId')}"


def services(jar):
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("META-INF/services/") and not name.endswith("/"):
                for line in archive.read(name).decode("utf-8").splitlines():
                    provider = line.partition("#")[0].strip()
                    if provider:
                        yield f"{jar.name}\t{name.split('/')[-1]}\t{provider}"


def libraries(package, directory):
    directory.mkdir()
    with tarfile.open(package, "r|gz") as archive:
        for member in archive:
            path = Path(member.name)
            if member.isfile() and len(path.parts) == 3 and path.parts[1] == "lib" and path.suffix == ".jar":
                # Copy only flat JAR names, never unpack repository configuration or scripts.
                with (directory / path.name).open("xb") as dest:
                    shutil.copyfileobj(archive.extractfile(member), dest)
                yield member.name


def probe(work, role, omit):
    jars = sorted((work / role).glob("*.jar"))
    if omit:
        candidate, = (work / role).glob("freemarker-*.jar")
        jars.remove(candidate)
    variant = "without-freemarker" if omit else "baseline"
    cwd = work / f"{role}-{variant}"
    cwd.mkdir()
    cp = os.pathsep.join(map(str, [work, *jars]))
    env = {"DDH_HOME": str(cwd), "HOME": str(cwd), "PATH": os.environ["PATH"]}
    java = Path(os.environ["JAVA_HOME"]) / "bin" / "java"
    run = subprocess.run([java, "-Duser.home=.", "-cp", cp, "RuntimeProbe", role], cwd=cwd,
                         env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=90)
    lines = [line for line in run.stdout.splitlines() if line.startswith("probe ")]
    if omit and role == "worker":
        if not run.returncode or "NoClassDefFoundError: freemarker/template/" not in run.stdout:
            raise RuntimeError("Expected missing Worker template class\n" + run.stdout)
        lines.append("probe worker-template=missing-class")
    elif run.returncode or not lines:
        raise RuntimeError(f"{role} {variant} failed\n{run.stdout}")
    return [f"{role}\t{variant}\t{line}" for line in lines]


def collect(output):
    output.mkdir(parents=True, exist_ok=False)
    version = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    poms = [Path("pom.xml")]
    paths = []
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        work = Path(tmp).resolve()
        for role in ("common", *CONSUMERS):
            module = Path("datasophon-" + role)
            poms.append(module / "pom.xml")
            target = module / "target"
            tree = (target / "runtime-tree.txt").read_text(encoding="utf-8")
            if not tree.startswith(f"com.datasophon:{module}:jar:") or "org.freemarker:freemarker:jar:" not in tree:
                raise ValueError(f"Wrong module or changed candidate for {module}")
            paths.extend(dependency_paths(tree))
            if role == "common":
                continue
            package, = target.glob("*.tar.gz")
            files = sorted(libraries(package, work / role))
            if not any("/lib/datasophon-common-" in name for name in files):
                raise ValueError(f"Missing common JAR in {package}")
            (output / f"{role}.lib").write_text("\n".join(files) + "\n", encoding="utf-8")
            providers = sorted(row for jar in (work / role).glob("*.jar") for row in services(jar))
            (output / f"{role}.spi").write_text("\n".join(providers) + "\n", encoding="utf-8")

        (output / "paths.txt").write_text("\n".join(sorted(paths)) + "\n", encoding="utf-8")
        excludes = [row for pom in poms for row in exclusions(pom)]
        for descriptor in [Path("datasophon-" + role, "src/main/resources/assembly.xml") for role in ("worker", "api")]:
            for item in ET.parse(descriptor).findall(".//{*}dependencySet/{*}excludes/{*}exclude"):
                excludes.append(f"{descriptor}\tassembly\t{item.text}")
        (output / "exclusions.tsv").write_text("\n".join(sorted(excludes)) + "\n", encoding="utf-8")
        cp = os.pathsep.join(str(work / role / "*") for role in CONSUMERS)
        javac = Path(os.environ["JAVA_HOME"]) / "bin" / "javac"
        subprocess.run([javac, "-proc:none", "-cp", cp, "-d", work, PROBE], check=True)
        rows = [row for role in CONSUMERS for omit in (False, True) for row in probe(work, role, omit)]
        (output / "probes.tsv").write_text("\n".join(rows) + "\n", encoding="utf-8")
    (output / "commit.txt").write_text(version + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new report directory")
    collect(parser.parse_args().output)
