#!/usr/bin/env python3
"""Writes sbom.cdx.json (CycloneDX 1.6): the libraries of the release build and the native code in its APK, with
their suppliers and dependencies, the time and the author.

Run after `./gradlew :app:assembleRelease`, from anywhere. SBOM_AUTHOR overrides the author's name.
"""
import datetime
import hashlib
import json
import os
import pathlib
import re
import subprocess
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
CACHE = pathlib.Path(os.environ.get("GRADLE_USER_HOME", pathlib.Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
AUTHOR = os.environ.get("SBOM_AUTHOR", "PDSync project")
ROOT_REF = "pkg:generic/pdsync"

# Who publishes a Maven group. Other groups: the organisation or developer named in the POM.
MAVEN_SUPPLIERS = {
    "androidx.": "Google LLC", "com.google.": "Google LLC", "me.proton": "Proton AG",
    "org.jetbrains": "JetBrains s.r.o.", "com.squareup.": "Square, Inc.",
}


def sha256(data):
    return [{"alg": "SHA-256", "content": hashlib.sha256(data).hexdigest()}]


def ref(group, name, version):
    return f"pkg:maven/{group}/{name}@{version}"


def resolved():
    """Everything on the release runtime classpath, and which of it each part asks for."""
    tree = subprocess.run(
        [str(ROOT / "gradlew"), "-q", ":app:dependencies", "--configuration", "releaseRuntimeClasspath"],
        cwd=ROOT, check=True, capture_output=True, text=True,
    ).stdout
    found = set()
    edges = {ROOT_REF: set()}
    path = [ROOT_REF]
    for line in tree.splitlines():
        start = re.match(r"([| ]*)[+\\]--- ", line)
        if not start:
            continue
        depth = len(start.group(1)) // 5
        del path[depth + 1:]
        # "(c)" is only a version constraint, "(n)" was not resolved.
        if line.endswith(("(c)", "(n)")):
            continue
        rest = line[start.end():]
        if rest.startswith("project "):
            # The app's own modules: what they ask for, the app asks for.
            path.append(path[depth])
            continue
        match = re.match(r"([\w.\-]+):([\w.\-]+)(?::(?:\{[^}]*\}|([\w.\-]+)))?(?: -> ([\w.\-]+))?", rest)
        if not match or not (match.group(4) or match.group(3)):
            raise SystemExit(f"Cannot read the dependency line: {line}")
        dependency = (match.group(1), match.group(2), match.group(4) or match.group(3))
        found.add(dependency)
        child = ref(*dependency)
        if child != path[depth]:
            edges.setdefault(path[depth], set()).add(child)
        edges.setdefault(child, set())
        path.append(child)
    if not found:
        raise SystemExit("No dependencies found")
    return sorted(found), edges


def files_of(group, name, version):
    return CACHE / group / name / version


def artifacts(group, name, version):
    return sorted(
        p for p in files_of(group, name, version).glob("*/*")
        if p.suffix in (".aar", ".jar") and "-sources" not in p.name
    )


def maven_supplier(group, poms):
    for prefix, supplier in MAVEN_SUPPLIERS.items():
        if group.startswith(prefix):
            return supplier
    for text in poms:
        for block in ("organization", "developer"):
            match = re.search(rf"<{block}>.*?<name>([^<]+)</name>.*?</{block}>", text, re.S)
            if match:
                return match.group(1).strip()
    return None


def library(group, name, version):
    component = {
        "type": "library", "group": group, "name": name, "version": version,
        "purl": ref(group, name, version),
        "bom-ref": ref(group, name, version),
    }
    artifact = artifacts(group, name, version)
    if artifact:
        component["hashes"] = sha256(artifact[0].read_bytes())
    poms = [p.read_text(errors="replace") for p in files_of(group, name, version).glob("*/*.pom")]
    supplier = maven_supplier(group, poms)
    if supplier:
        component["supplier"] = {"name": supplier}
    for pom in poms:
        names = re.findall(r"<license>\s*<name>([^<]+)</name>", pom)
        if names:
            component["licenses"] = [{"license": {"name": n.strip()}} for n in names]
    return component


def go_supplier(module):
    if module.startswith("golang.org/"):
        return "The Go Authors"
    if module.startswith("google.golang.org/"):
        return "Google LLC"
    # The account or domain the module is published under.
    parts = module.split("/")
    return parts[1] if parts[0] == "github.com" else parts[0]


def packaged_in(dependencies):
    """Which library ships each .so file."""
    owners = {}
    for dependency in dependencies:
        for artifact in artifacts(*dependency):
            with zipfile.ZipFile(artifact) as archive:
                for entry in archive.namelist():
                    if entry.startswith("jni/") and entry.endswith(".so"):
                        owners.setdefault("lib/" + entry.removeprefix("jni/"), dependency)
    return owners


def native(dependencies, suppliers, edges):
    """The .so files, with the versions that can be read from them."""
    apks = sorted((ROOT / "app/build/outputs/apk/release").glob("*.apk"), key=os.path.getmtime)
    if not apks:
        raise SystemExit("Build the release APK first")
    owners = packaged_in(dependencies)
    parts = []

    def part(parent, component, supplier):
        component["supplier"] = {"name": supplier}
        parts.append(component)
        edges.setdefault(parent, set()).add(component["bom-ref"])
        edges.setdefault(component["bom-ref"], set())

    with zipfile.ZipFile(apks[-1]) as apk:
        for entry in sorted(n for n in apk.namelist() if n.endswith(".so")):
            data = apk.read(entry)
            if entry not in owners:
                raise SystemExit(f"No library ships {entry}")
            owner = ref(*owners[entry])
            part(owner, {"type": "file", "name": entry, "bom-ref": entry, "hashes": sha256(data)}, suppliers[owner])
            openssl = re.search(rb"OpenSSL (\d+\.\d+\.\d+) \d+ \w+ \d{4}", data)
            if openssl:
                version = openssl.group(1).decode()
                part(entry, {
                    "type": "library", "name": "openssl", "version": version,
                    "purl": f"pkg:generic/openssl@{version}", "bom-ref": f"{entry}#openssl",
                }, "OpenSSL Project")
            go = re.search(rb"go(1\.\d+\.\d+)", data) if entry.endswith("libgojni.so") else None
            if go:
                version = go.group(1).decode()
                part(entry, {
                    "type": "library", "name": "stdlib", "version": version,
                    "purl": f"pkg:golang/stdlib@{version}", "bom-ref": f"{entry}#go",
                }, "The Go Authors")
                for module, version in sorted(set(re.findall(rb"dep\t([\w./\-]+)\t(v[\w.\-+]+)", data))):
                    module, version = module.decode(), version.decode()
                    part(entry, {
                        "type": "library", "name": module, "version": version,
                        "purl": f"pkg:golang/{module}@{version}", "bom-ref": f"{entry}#{module}",
                    }, go_supplier(module))
    return parts


def main():
    version = re.search(r'versionName = "([^"]+)"', (ROOT / "app/build.gradle.kts").read_text()).group(1)
    dependencies, edges = resolved()
    libraries = [library(*dependency) for dependency in dependencies]
    suppliers = {c["bom-ref"]: c.get("supplier", {}).get("name", "unknown") for c in libraries}
    components = libraries + native(dependencies, suppliers, edges)
    bom = {
        "bomFormat": "CycloneDX", "specVersion": "1.6", "version": 1,
        "metadata": {
            "timestamp": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "authors": [{"name": AUTHOR}],
            "tools": {"components": [{"type": "application", "name": "scripts/sbom.py"}]},
            "supplier": {"name": AUTHOR},
            "component": {
                "type": "application", "name": "PDSync", "version": version, "bom-ref": ROOT_REF,
                "supplier": {"name": AUTHOR},
            },
        },
        "components": components,
        "dependencies": [{"ref": r, "dependsOn": sorted(on)} for r, on in sorted(edges.items())],
    }
    (ROOT / "sbom.cdx.json").write_text(json.dumps(bom, indent=2) + "\n")
    missing = [c["bom-ref"] for c in components if "supplier" not in c]
    print(f"sbom.cdx.json: {len(components)} components, {len(missing)} without a known supplier {missing}")


if __name__ == "__main__":
    main()
