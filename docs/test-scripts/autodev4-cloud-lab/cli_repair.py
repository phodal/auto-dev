#!/usr/bin/env python3
"""Verify a real local-model edit, then reopen SQLite in a read-only CLI process."""
import argparse
import collections
import contextlib
import json
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import tempfile
import time


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=Path(__file__).resolve().parents[3])
    parser.add_argument('--model', default='Qwen4-35B-A3B-oQ4e-mtp')
    parser.add_argument('--model-port', type=int, default=18001)
    args = parser.parse_args()
    project = args.project.resolve()
    cli = project / 'cli/build/install/autodev3/bin/autodev3'
    require(cli.is_file(), 'Build :cli:installDist first')
    env = {k: v for k, v in os.environ.items() if k in ('PATH', 'JAVA_HOME', 'TMPDIR', 'LANG', 'HOME')}
    env.update(AUTODEV3_MODEL=args.model, AUTODEV3_BASE_URL=f'http://127.0.0.1:{args.model_port}/v1',
               AUTODEV3_API='openai-completions')
    directory = Path(tempfile.mkdtemp(prefix='cli-repair-', dir=project / 'build'))
    print('OUTPUT', directory, flush=True)
    workspace = directory / 'fixture'
    workspace.mkdir()
    marker = secrets.token_hex(7)
    label = workspace / 'label.txt'
    label.write_text(marker + '\n')
    source = workspace / 'math.mjs'
    before = 'export const increment = n => n - 1;\n'
    source.write_text(before)
    checks = ('import assert from "node:assert/strict";\nimport { increment } from "./math.mjs";\n'
              'assert.equal(increment(4),5);\nassert.equal(increment(-1),0);\n')
    check_file = workspace / 'check.mjs'
    check_file.write_text(checks)

    def test():
        return subprocess.run(['node', 'check.mjs'], cwd=workspace, env=env,
                              capture_output=True, text=True, timeout=20)

    failed = test()
    require(failed.returncode != 0 and '3 !== 5' in failed.stderr, 'Expected a red baseline')
    report = {'baseline': 'failed as expected', 'model': args.model}
    command = [str(cli), '--workspace', str(workspace), '--state-dir', str(directory / 'state'),
               '--store', 'sqlite', '--session', 'omlx-repair', '--no-resources', '--json']

    def turn(name, prompt, flags):
        start = time.monotonic()
        result = subprocess.run([*command, *flags, '--', prompt], cwd=workspace, env=env,
                                capture_output=True, text=True, timeout=180)
        (directory / f'{name}.jsonl').write_text(result.stdout)
        (directory / f'{name}.stderr').write_text(result.stderr)
        result.check_returncode()
        events = [json.loads(line) for line in result.stdout.splitlines()]
        require(events[-1]['type'] == 'agent_end', 'Missing final event')
        message = events[-1]['messages'][-1]
        reply = ''.join(x['text'] for x in message['content'] if x['type'] == 'text')
        require(message['stopReason'] == 'stop' and marker in reply and '+' in reply, 'Unexpected final answer')
        require(not any(x['type'] == 'tool_execution_end' and x['isError'] for x in events), 'Tool failed')
        tools = [(x['toolName'], x['args'].get('path')) for x in events if x['type'] == 'tool_execution_start']
        report[name] = {'seconds': round(time.monotonic() - start, 2), 'tools': tools, 'markerReturned': True}
        return collections.Counter(tools)

    tools = turn('repair', 'Read label.txt, math.mjs and check.mjs using read once each. Use edit exactly once to '
                 'replace only the incorrect operator in math.mjs so the tests pass. Do not run any commands. '
                 'Reply with the label and the corrected operator symbol only.', ['--allow-write'])
    expected = [('read', 'label.txt'), ('read', 'math.mjs'), ('read', 'check.mjs'), ('edit', 'math.mjs')]
    require(tools == collections.Counter(expected), 'Unexpected tool calls or paths')
    require(check_file.read_text() == checks and label.read_text() == marker + '\n', 'Fixture changed')
    require(source.read_text() == before.replace(' - ', ' + '), 'Unexpected edit')
    require(set(workspace.iterdir()) == {source, check_file, label}, 'Unexpected workspace files')
    # Run only the exact, validated fixture. The agent has no shell capability.
    test().check_returncode()
    label.unlink()
    tools = turn('reopen', 'Read math.mjs once. From the previous conversation, repeat the exact previous label '
                 'and the current operator symbol. Do not read label.txt or any other file.', [])
    require(tools == collections.Counter([('read', 'math.mjs')]), 'Unexpected tools after reopen')
    require(check_file.read_text() == checks and source.read_text() == before.replace(' - ', ' + '), 'Read-only turn changed files')
    require(set(workspace.iterdir()) == {source, check_file}, 'Unexpected files after reopen')
    # Both CLI processes have exited. Never ignore uncheckpointed WAL records in an immutable snapshot.
    file = directory / 'state/autodev.sqlite'
    wal = file.with_name(file.name + '-wal')
    require(not wal.exists() or wal.stat().st_size == 0, 'Pending WAL entries after CLI exit')
    with contextlib.closing(sqlite3.connect(file.as_uri() + '?mode=ro&immutable=1', uri=True)) as db:
        report['tasks'] = dict(db.execute('SELECT kind,count(*) FROM tasks GROUP BY kind'))
        require(not db.execute("SELECT 1 FROM tasks WHERE status <> 'COMPLETED'").fetchall(), 'Unfinished task')
        require(report['tasks']['EXTENSION'] == 2 and report['tasks']['TOOL_CALL'] == 5, 'Unexpected journal')
        require(db.execute('SELECT count(*),count(result_json) FROM receipts').fetchone() == (1, 1), 'Receipt mismatch')
    report.update(checks='passed', completedReceipts=1)
    (directory / 'summary.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report))


if __name__ == '__main__':
    main()
