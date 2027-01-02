#!/usr/bin/env python3
"""用独立客户端和真实本机模型验证交接、重启、双订阅及重发。"""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import time

from handoff import compile_lab, server_env
from http_probe import check
from run import HERE, port, start


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model', default='Qwen4-35B-A3B-oQ4e-mtp')
    parser.add_argument('--model-port', type=int, default=18001)
    args = parser.parse_args()
    build = HERE.parents[2] / 'build'
    build.mkdir(exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix='handoff-', dir=build))
    print('OUTPUT', work, flush=True)
    server = work / 'server'
    a, b = work / 'a', work / 'b'
    # Compile once, outside the readiness budget, and restart with exactly the same classes.
    compile_lab(HERE, server_env())
    number = port()
    base = [sys.executable, str(HERE / 'handoff.py'), '--port', str(number)]
    cmd = [*base, '--state-dir', '.']
    launch = [*base, '--state-dir', str(server), 'serve', '--no-build', '--model', args.model, '--model-port', str(args.model_port)]

    def call(directory, *params, error_status=None):
        result = subprocess.run([*cmd, *params], cwd=directory, text=True, capture_output=True, timeout=195)
        if error_status is not None:
            check(result.returncode != 0 and f'HTTP {error_status} ' in result.stderr, f'Expected HTTP {error_status}')
            return
        check(result.returncode == 0, f'{params[0]} failed: {result.stderr} {result.stdout}')
        return json.loads(result.stdout)

    def observed(log):
        # Ignore an incomplete last line while the subscriber is writing.
        return [json.loads(line) for line in log.read_text().splitlines(keepends=True) if line.endswith('\n')]

    subscribers = []

    def watch(stack, client):
        log = client / 'events.jsonl'
        output = stack.enter_context(log.open('w'))
        process = stack.enter_context(subprocess.Popen([*cmd, 'watch'], cwd=client, stdout=output))
        subscribers.append(process)
        stack.callback(process.terminate)
        return log

    def await_events(logs, ready):
        deadline = time.monotonic() + 10
        while True:
            check(all(child.poll() is None for child in subscribers), 'Subscriber terminated early')
            if all(ready(observed(log)) for log in logs):
                return
            check(time.monotonic() < deadline, 'Missing watch events')
            time.sleep(.05)

    prompt = 'Remember this handoff label for our next turn. Reply with exactly this label and nothing else: '
    marker = secrets.token_hex(7)
    followup = 'What was the exact handoff label from my previous message? Respond only with that label.'
    with contextlib.ExitStack() as stack:
        stop = start(stack, launch, work / 'gateway.log', number, os.environ)
        for client in (a, b):
            client.mkdir(mode=0o700)
            shutil.copy(server / 'token', client / 'token')
            stack.callback((client / 'token').unlink)
        invalid = work / 'invalid'
        invalid.mkdir(mode=0o700)
        token = invalid / 'token'
        token.write_text(secrets.token_urlsafe(32))
        token.chmod(0o600)
        call(invalid, 'watch', '--once', error_status=401)
        # A has no open process when B approves the command.
        call(a, 'submit', 'r1', prompt + marker)
        call(a, 'wait', 'r1', '--waiting')
        snapshot = call(a, 'watch', '--once')
        check(snapshot['kind'] == 'snapshot' and not snapshot['messages'], 'Unexpected initial history')
        call(invalid, 'approve', 'r1', error_status=401)
        check(call(b, 'status', 'r1')['status'] == 'WAITING', 'B cannot see the pending request')
        call(b, 'approve', 'r1')
        first = call(b, 'wait', 'r1')
        check(first['answer'].strip() == marker, 'First answer mismatch')
        call(b, 'submit', 'r2', followup)
        pending = call(b, 'wait', 'r2', '--waiting')
        call(a, 'submit', 'r3', 'This request will be denied.')
        check(call(b, 'status', 'r3')['status'] == 'QUEUED', 'Second writer broke FIFO')
        stop()
        start(stack, launch, work / 'restart.log', number, os.environ)
        call(invalid, 'watch', '--after', snapshot['cursor'], '--once', error_status=401)
        check(call(a, 'status', 'r2') == pending, 'Approval deadline changed on restart')
        logs = [watch(stack, client) for client in (a, b)]
        await_events(logs, lambda rows: rows and rows[0]['kind'] == 'snapshot')
        call(b, 'approve', 'r2')
        second = call(a, 'wait', 'r2')
        check(second['answer'].strip() == marker and marker not in followup, 'Lost history')
        call(b, 'wait', 'r3', '--waiting')
        call(a, 'deny', 'r3')
        check(call(b, 'status', 'r3')['status'] == 'DENIED', 'Missing denial')
        await_events(logs, lambda rows: sum(len(e['messages']) for e in rows) >= 4)
        replay = call(a, 'watch', '--once', '--after', snapshot['cursor'])
        expected = [{'role': role, 'text': text} for role, text in (
            ('user', prompt + marker), ('assistant', first['answer']), ('user', followup), ('assistant', second['answer']))]
        check(replay['kind'] == 'delta' and replay['messages'] == expected, 'Reconnect skipped or duplicated a message')
        for log in logs:
            check([m for row in observed(log) for m in row['messages']] == expected, 'Subscribers disagree')
        check(call(b, 'submit', 'r1', prompt + marker) == first, 'Submission changed on replay')
        call(b, 'submit', 'r1', 'changed', error_status=409)
        check(call(a, 'approve', 'r2')['decision'] == 'DUPLICATE', 'Expected duplicate approval')
        call(a, 'deny', 'r2', error_status=409)
        check(call(b, 'watch', '--once')['cursor'] == replay['cursor'], 'Replay mutated the conversation')
    check((server / 'trace.txt').read_text().splitlines() == ['MODEL_REQUEST'] * 2, 'Unexpected model calls')
    report = dict(model=args.model, initialCursor=snapshot['cursor'], finalCursor=replay['cursor'],
                  modelCalls=2, subscribers=2, restoredDeadline=True, recalledLabel=True, rejectedQueuedRequest=True)
    (work / 'summary.json').write_text(json.dumps(report, indent=2) + '\n')
    print('PASS', json.dumps(report))


if __name__ == '__main__':
    main()
