#!/bin/bash
# Isolate generated outputs and project caches while retaining the local Gradle user cache.
set -euo pipefail
cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
command -v python3 >/dev/null
out=$(mktemp -d "${TMPDIR:-/tmp}/autodev4-check.XXXXXXXX")
echo "临时构建目录为 $out" >&2

# Include new sources as well as edited tracked files. Never traverse links or copy a workspace wholesale.
git ls-files -z -co --exclude-standard -- autodev4 | python3 -c '
import os, shutil, sys
from pathlib import Path

target = Path(sys.argv[1])
fixed = {
    ".gitattributes", ".gitignore", ".node-version", "build.gradle.kts", "gradle.properties",
    "settings.gradle.kts", "gradlew", "gradlew.bat", "gradle/libs.versions.toml",
    "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "cli/src/main/resources/autodev3-cli.properties",
    "conformance/package.json", "conformance/npm-shrinkwrap.json",
    "kotlin-js-store/package-lock.json", "kotlin-js-store/wasm/package-lock.json",
    "codemode/sidecar/package.json", "codemode/sidecar/package-lock.json", "codemode/sidecar/sidecar.mjs",
}
modules = {"ai", "agent", "coding-agent", "schema", "host", "cli", "codemode", "durable",
           "storage-sqlite", "storage-postgres", "gateway", "worker"}

def allowed(file):
    name = file.relative_to("autodev4")
    if str(name) in fixed:
        return True
    if any(p.startswith(".") or p in ("node_modules", "build") for p in name.parts):
        return False
    if len(name.parts) == 1:
        return name.suffix == ".md"
    module, folder = name.parts[:2]
    if module in modules:
        return (name.parts[1:] == ("build.gradle.kts",)
                or (folder == "src" and name.suffix in (".kt", ".java"))
                or (folder == "js" and name.suffix in (".mjs", ".cjs", ".ts", ".mts")))
    if module == "conformance":
        return name.suffix in (".mjs", ".ts")
    if module == "examples" and folder == "plugins":
        return name.suffix in (".java", ".mjs") or name.name in (
            "plugins.json", "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension")
    return False

for entry in set(sys.stdin.buffer.read().split(b"\0")) - {b""}:
    file = Path(os.fsdecode(entry))
    if not allowed(file) or any(p.is_symlink() for p in [file, *file.parents]) or not file.is_file():
        continue
    dest = target / file
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(file, dest)
' "$out"

test -x "$out/autodev4/gradlew"
if [ "${1:-}" = "--snapshot-only" ]; then
  printf '%s\n' "$out"
  exit 0
fi
cd "$out/autodev4"
if [ "$#" -eq 0 ]; then
  set -- :host:jvmTest :cli:test
fi
exec ./gradlew --offline --configuration-cache --build-cache --max-workers=2 "$@"
