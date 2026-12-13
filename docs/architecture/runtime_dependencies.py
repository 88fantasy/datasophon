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

CONSUMERS = {
    "api": ("datasophon-manager-{version}.tar.gz", "src/main/resources/assembly.xml"),
    "worker": ("datasophon-worker.tar.gz", "src/main/resources/assembly.xml"),
    "k8s-agent": ("datasophon-k8s-agent-{version}.tar.gz", "assemble/assembly.xml"),
}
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
                try:
                    content = archive.read(name).decode("utf-8")
                except UnicodeDecodeError as error:
                    raise ValueError(f"Invalid UTF-8 in {jar.name}!/{name}") from error
                for line in content.splitlines():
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
        candidates = [jar for jar in jars if jar.match("freemarker-*.jar")]
        if len(candidates) != 1:
            raise ValueError(f"{role}: FreeMarker comparison requires exactly one freemarker-*.jar")
        jars.remove(candidates[0])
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
        if (not run.returncode or "NoClassDefFoundError: freemarker/template/Template\n" not in run.stdout
                or "at RuntimeProbe$Worker.render(" not in run.stdout):
            raise RuntimeError("Expected missing FreeMarker class in probe fixture\n" + run.stdout)
        lines.append("probe worker-template=missing-class")
    elif run.returncode or not lines:
        raise RuntimeError(f"{role} {variant} failed\n{run.stdout}")
    return [f"{role}\t{variant}\t{line}" for line in lines]


def run_probes(work, mode):
    if not os.environ.get("JAVA_HOME"):
        raise ValueError("Set JAVA_HOME to JDK 21 to run JVM probes")
    cp = os.pathsep.join(str(work / role / "*") for role in CONSUMERS)
    javac = Path(os.environ["JAVA_HOME"]) / "bin" / "javac"
    subprocess.run([javac, "-proc:none", "-cp", cp, "-d", work, PROBE], check=True)
    variants = (False, True) if mode == "freemarker" else (False,)
    return [row for role in CONSUMERS for omit in variants for row in probe(work, role, omit)]


def collect(output, probes=None):
    output.mkdir(parents=True, exist_ok=False)
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    poms = [Path("pom.xml")]
    descriptors = []
    paths = []
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        work = Path(tmp).resolve()
        for role in ("common", *CONSUMERS):
            module = Path("datasophon-" + role)
            poms.append(module / "pom.xml")
            target = module / "target"
            tree = (target / "runtime-tree.txt").read_text(encoding="utf-8")
            root = tree.partition("\n")[0]
            match = re.fullmatch(rf"com.datasophon:{module}:jar:([\w.-]+)", root)
            if not match:
                raise ValueError(f"Unexpected dependency tree root for {module}: {root}")
            paths.extend(dependency_paths(tree))
            if role == "common":
                continue
            filename, descriptor = CONSUMERS[role]
            descriptors.append(module / descriptor)
            package = target / filename.format(version=match[1])
            if not package.is_file():
                raise FileNotFoundError(f"Missing release package {package}; build with the default Maven profile")
            files = sorted(libraries(package, work / role))
            if not any("/lib/datasophon-common-" in name for name in files):
                raise ValueError(f"Missing common JAR in {package}")
            (output / f"{role}.lib").write_text("\n".join(files) + "\n", encoding="utf-8")
            providers = sorted(row for jar in (work / role).glob("*.jar") for row in services(jar))
            (output / f"{role}.spi").write_text("\n".join(providers) + "\n", encoding="utf-8")

        (output / "paths.txt").write_text("\n".join(sorted(paths)) + "\n", encoding="utf-8")
        excludes = [row for pom in poms for row in exclusions(pom)]
        for descriptor in descriptors:
            for item in ET.parse(descriptor).findall(".//{*}dependencySet/{*}excludes/{*}exclude"):
                excludes.append(f"{descriptor}\tassembly\t{item.text}")
        (output / "exclusions.tsv").write_text("\n".join(sorted(excludes)) + "\n", encoding="utf-8")
        if probes:
            rows = run_probes(work, probes)
            (output / "probes.tsv").write_text("\n".join(rows) + "\n", encoding="utf-8")
    (output / "commit.txt").write_text(commit + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new report directory")
    parser.add_argument("--probes", choices=("baseline", "freemarker"),
                        help="probe each release as built, or also compare without FreeMarker (default: inventory only)")
    args = parser.parse_args()
    collect(args.output, args.probes)
