"""Reproduce public, historical AutoDev fixes strictly from their parent snapshots."""

import os
import re
import shutil
import subprocess
import tempfile
import tomllib
from pathlib import Path

from autodev import ROOT, write_tree

FIXES = {
    "symbol-index": "b375d2f9b4c3f1c54ce9a48533279b00337d8c40",
    "declaration-spans": "07fc12a988ed9d931abc12cefe4044b2dccca41e",
}
CONTEXT = "context-engine/src/commonMain/kotlin/cc/unitmesh/autodev/context"


def sources(name, *, repaired=False):
    revision = FIXES[name] + ("" if repaired else "^")

    def show(file):
        return subprocess.check_output(
            ["git", "--no-replace-objects", "-C", ROOT, "show", f"{revision}:{CONTEXT}/{file}"],
            text=True,
        )

    index = show("Index.kt")
    # Include the real data model and path classifier. Omit unrelated indexing dependencies.
    declarations = index[: index.index("internal data class IndexedFile")].rstrip()
    classify = index[index.index("internal fun classify(") : index.index("internal fun buildIndex(")]
    return {
        "src/Types.kt": declarations + "\n\n" + classify.rstrip() + "\n",
        "src/Symbols.kt": show("Symbols.kt"),
    }


def compiler():
    """Locate the root build's Kotlin compiler, without adding a Gradle project or downloading anything."""
    version = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]["kotlin"]
    cache = (
        Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    )

    def jar(artifact, v=version, group="org.jetbrains.kotlin"):
        paths = list((cache / group / artifact / v).glob(f"*/{artifact}-{v}.jar"))
        if len(paths) != 1:
            raise RuntimeError(f"需要 Gradle 本地缓存中的 {artifact} {v}，请先构建 CLI")
        return paths[0].resolve()

    stdlib = jar("kotlin-stdlib")
    paths = [
        stdlib,
        jar("kotlin-compiler-embeddable"),
        jar("kotlin-build-tools-api"),
        jar("kotlin-daemon-embeddable"),
        jar("kotlin-reflect", "1.6.10"),
        jar("kotlinx-coroutines-core-jvm", "1.8.0", "org.jetbrains.kotlinx"),
        jar("annotations", "13.0", "org.jetbrains"),
    ]
    java = Path(shutil.which("java") or "").resolve(strict=True)
    return java, stdlib, os.pathsep.join(map(str, paths))


def jvm_check(source, script, expected):
    """Isolate generated code in a short-lived, unprivileged macOS process."""
    sandbox = "/usr/bin/sandbox-exec"
    if not Path(sandbox).is_file():
        raise RuntimeError("本地 Kotlin 历史题的事后验证需要 macOS sandbox-exec")
    java, stdlib, classpath = compiler()
    with tempfile.TemporaryDirectory(prefix="autodev-kotlin-") as tmp:
        cwd = Path(tmp).resolve() / "input"
        write_tree(cwd, source | {"Judge.kt": script.read_text()})
        args = [
            java,
            "-Xmx512m",
            "-XX:ActiveProcessorCount=2",
            "-XX:-UsePerfData",
            "-cp",
            classpath,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib",
            "-no-reflect",
            "-classpath",
            stdlib,
            "-d",
            "classes",
            "src/Symbols.kt",
            "src/Types.kt",
            "Judge.kt",
        ]
        compile = subprocess.run(
            args, env={}, cwd=cwd, text=True, capture_output=True, timeout=60, check=False
        )
        if compile.returncode:
            if "error:" not in compile.stderr:
                raise RuntimeError(compile.stderr[:400])
            return {"passed": 0, "total": expected, "reason": "编译失败", "tap": compile.stderr}
        # No network, subprocesses, user files or writes; only read classes and the standard library here.
        shutil.copyfile(stdlib, cwd / "stdlib.jar")
        profile = """(version 1)(allow default)
            (deny network*)(deny file-write*)(deny process-exec)
            (allow process-exec (literal (param "JAVA")))
            (deny file-read-data (subpath "/Users") (subpath "/Volumes") (subpath "/private/tmp")
                 (subpath "/private/var/folders"))
            (allow file-read-data (subpath (param "JDK")) (subpath (param "CLASSES")))"""
        cmd = [
            sandbox,
            "-D",
            f"JAVA={java}",
            "-D",
            f"JDK={java.parents[1]}",
            "-D",
            f"CLASSES={cwd}",
            "-p",
            profile,
            java,
            "-XX:-UsePerfData",
            "-XX:+DisableAttachMechanism",
            "-Xmx128m",
            "-cp",
            "classes:stdlib.jar",
            "cc.unitmesh.autodev.context.JudgeKt",
        ]
        try:
            result = subprocess.run(
                cmd, env={}, cwd=cwd, timeout=10, check=False, capture_output=True, text=True
            )
        except subprocess.TimeoutExpired:
            return {"passed": 0, "total": expected, "reason": "超时", "tap": ""}
        groups = re.findall(r"^([a-z0-9-]+)=(ok|fail)$", result.stdout, re.MULTILINE)
        log = result.stdout + result.stderr
        if result.returncode or len(groups) != expected or len(dict(groups)) != expected:
            return {"passed": 0, "total": expected, "reason": "验收进程异常或未运行完整用例", "tap": log}
        return {"passed": sum(v == "ok" for _, v in groups), "total": expected, "reason": "", "tap": log}
