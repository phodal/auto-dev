#!/usr/bin/env python3
"""Compare AutoDev's Memora entrypoint with a direct Memora binary on the public snapshot."""
import argparse
import csv
import json
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

REV = "28c65525a1a5b6b5b3aa36e4d41d48457d60a171"


def cases(benchmarks: Path):
    rows = []
    for group in ("memora", "holdout"):
        with (benchmarks / f"eval/{group}.tsv").open() as src:
            rows.extend(dict(case, group=group) for case in csv.DictReader(src, delimiter="\t"))
    return rows


def snapshot(tmp: Path, memora: Path) -> Path:
    repo = tmp / "public"
    repo.mkdir()
    data = subprocess.check_output(["git", "archive", REV], cwd=memora)
    subprocess.run(["tar", "-x"], input=data, cwd=repo, check=True)
    subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
    subprocess.run(["git", "add", "-f", "."], cwd=repo, check=True)
    return repo


def invoke(binary: Path, db: Path, home: Path, repo: Path, *command, env=None):
    raw = subprocess.check_output(
        [str(binary), "--db", str(db), "--home", str(home), "--project", str(repo), *command],
        timeout=600,
        env=env,
    )
    return json.loads(raw)


def hits(result):
    return [
        (hit.get("path"), hit.get("name"), hit.get("start"), hit.get("end"))
        for hit in result.get("hits", [])
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--memora", type=Path, required=True, help="Memora binary")
    parser.add_argument("--autodev", type=Path, required=True, help="AutoDev CLI that forwards Memora flags")
    parser.add_argument("--source", type=Path, required=True, help="Memora git checkout containing the snapshot")
    parser.add_argument("--benchmarks", type=Path, required=True)
    args = parser.parse_args()
    env = dict(__import__("os").environ)
    env["MEMORA_BIN"] = str(args.memora.resolve())
    mismatches = 0
    with TemporaryDirectory() as folder:
        tmp = Path(folder).resolve()
        repo = snapshot(tmp, args.source)
        home = tmp / "home"
        home.mkdir()
        direct_db = tmp / "direct.db"
        auto_db = tmp / "auto.db"
        invoke(args.memora, direct_db, home, repo, "scan")
        invoke(args.autodev, auto_db, home, repo, "scan", env=env)
        direct_index = invoke(args.memora, direct_db, home, repo, "code-index")
        auto_index = invoke(args.autodev, auto_db, home, repo, "code-index", env=env)
        for key in ("symbols", "parsed", "updated"):
            if direct_index.get(key) != auto_index.get(key):
                print(f"index {key}: memora={direct_index.get(key)} autodev={auto_index.get(key)}", file=sys.stderr)
                mismatches += 1
        for i, case in enumerate(cases(args.benchmarks), 1):
            direct = invoke(args.memora, direct_db, home, repo, "code", case["query"], "--limit", "12", "--lexical")
            auto = invoke(args.autodev, auto_db, home, repo, "code", case["query"], "--limit", "12", "--lexical", env=env)
            if hits(direct) != hits(auto):
                mismatches += 1
                print(f"case {i} differs", file=sys.stderr)
                print(" memora ", hits(direct), file=sys.stderr)
                print(" autodev", hits(auto), file=sys.stderr)
            else:
                print(f"case {i} same {len(hits(direct))} hits")
        query = cases(args.benchmarks)[0]["query"]
        direct_task = invoke(args.memora, direct_db, home, repo, "task-context", query, "--budget", "4096")
        state = tmp / "autodev-state"
        state.mkdir()
        auto_task = json.loads(
            subprocess.check_output(
                [
                    str(args.autodev),
                    "task-context",
                    query,
                    "--workspace",
                    str(repo),
                    "--state-dir",
                    str(state),
                    "--budget",
                    "4096",
                ],
                env=env,
                timeout=600,
            )
        )
        if direct_task != auto_task:
            mismatches += 1
            print("task-context differs", file=sys.stderr)
        else:
            print("task-context same")
    if mismatches:
        raise SystemExit(f"{mismatches} mismatches")
    print("all cases match")


if __name__ == "__main__":
    main()
