"""Loopback regression for disconnected clients, independent admission and inbox redelivery."""
import json
import secrets
import subprocess
import time
import urllib.error
import urllib.request


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def probe(stack, env, work, project, port, start):
    directory = work / 'http-probe'
    directory.mkdir()
    marker = secrets.token_hex(6)
    (work / 'fixtures/http-turn.txt').write_text(marker + '\n')
    trace = directory / 'trace.txt'
    endpoint = f'http://127.0.0.1:{port}'
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    cmd = ['java', '-Xmx512m', '-cp', (project / 'build/cloud-lab.classpath').read_text(), 'lab.HttpProbeKt']
    settings = dict(env, LAB_HTTP_PORT=str(port), LAB_MARKER=marker, LAB_TRACE=str(trace), LAB_ACTION='http')

    prompt = 'Call read exactly once on the relative path http-turn.txt. Reply with the exact code from the file and nothing else.'

    def post(command, status):
        url = endpoint + '/v1/sessions/http-turn/submissions'
        try:
            body = json.dumps(dict(requestId='request-1', text=command)).encode()
            headers = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + env['LAB_BEARER']}
            response = opener.open(urllib.request.Request(url, data=body, headers=headers), timeout=10)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            check(response.status == status, f'Expected {status}, got {response.status}')
            if status == 202:
                check(json.load(response)['requestId'] == 'request-1', 'Request id changed')

    def watch(cursor=None):
        headers = {'Accept': 'text/event-stream', 'Authorization': 'Bearer ' + env['LAB_BEARER']}
        if cursor is not None:
            headers['Last-Event-ID'] = cursor
        req = urllib.request.Request(endpoint + '/sessions/http-turn/watch', headers=headers)
        with opener.open(req, timeout=10) as stream:
            fields = {}
            for line in stream:
                if not line.strip() and 'data' in fields:
                    # Gateway sends unnamed SSE messages. The payload distinguishes snapshots and deltas.
                    data = json.loads(fields['data'])
                    check(('ops' in data) != ('entries' in data), 'Unexpected watch payload')
                    return ('delta' if 'ops' in data else 'snapshot'), fields['id'], data
                name, _, value = line.decode().partition(':')
                fields[name] = value.strip()
        raise RuntimeError('Expected one complete SSE event')

    stop = start(stack, [*cmd, 'api'], directory / 'gateway.log', port, settings)
    post(prompt, 202)
    event, cursor, snapshot = watch()
    check(event == 'snapshot' and snapshot['entries'] == [] and cursor.startswith('0:'), 'Unexpected initial state')
    # Disconnect the subscriber. The job has not even been picked up yet.
    with (directory / 'runner.log').open('w') as log:
        runner = subprocess.Popen([*cmd, 'drain'], env=settings, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 30
            while not trace.exists() or 'PENDING_WITH_LEASE' not in trace.read_text():
                check(runner.poll() is None and time.monotonic() < deadline, 'Runner did not reach the barrier')
                time.sleep(.05)
            post(prompt, 202)
            post('changed', 409)
            stop()
            (directory / 'continue').touch()
            check(runner.wait(timeout=180) == 73, 'Runner missed the crash point')
        finally:
            if runner.poll() is None:
                runner.kill()
                runner.wait()
    start_time = time.monotonic()
    stop = start(stack, [*cmd, 'api'], directory / 'gateway-restart.log', port, settings)
    event, final_cursor, delta = watch(cursor)
    check(event == 'delta' and delta['seq'] > 0 and final_cursor == f'{delta["seq"]}:{delta["revision"]}',
          'Failed to replay from Last-Event-ID')
    entries = [op['entry'] for op in delta['ops'] if 'entry' in op]
    messages = [entry['message'] for entry in entries if 'message' in entry]
    check(sum(x['role'] == 'user' for x in messages) == 1, 'Duplicate user input')
    check(messages[-1]['role'] == 'assistant' and marker in json.dumps(messages[-1]), 'Missing final answer')
    time.sleep(max(0, start_time + 2.8 - time.monotonic()))
    with (directory / 'redeliver.log').open('w') as log:
        subprocess.run([*cmd, 'redeliver'], env=settings, timeout=30, check=True, stdout=log, stderr=subprocess.STDOUT)
    post(prompt, 202)
    _, replay_cursor, replay = watch()
    check(replay_cursor.split(':')[0] == final_cursor.split(':')[0] and replay['seq'] == len(entries), 'Unexpected journal mutation on redelivery')
    request = urllib.request.Request(endpoint + '/v1/sessions/http-turn/submissions/request-1',
                                     headers={'Authorization': 'Bearer ' + env['LAB_BEARER']})
    with opener.open(request, timeout=10) as response:
        view = json.load(response)
        check(view['status'] == 'COMPLETED' and marker in view['answer'], 'Missing archived result')
    lines = trace.read_text().splitlines()
    check(lines[-1] == 'REDELIVERY_NO_EFFECT' and lines.count('MODEL_REQUEST') == 2, 'Effect repeated')
    stop()
    report = dict(initialCursor=cursor, finalCursor=final_cursor, submit=202, duplicateWhileRunning=202, conflict=409,
                  gatewayOfflineDuringInference=True, recoveredEvent=event, modelCalls=2, callsOnRedelivery=0,
                  messages=[m['role'] for m in messages], stableAfterRedelivery=True)
    (directory / 'summary.json').write_text(json.dumps(report, indent=2) + '\n')
    print('HTTP', json.dumps(report), flush=True)
    original_takeover(env, work, cmd)


def original_takeover(env, work, cmd):
    directory = work / 'original-takeover'
    directory.mkdir()
    trace = directory / 'trace.txt'
    marker = secrets.token_hex(6)
    (work / 'fixtures/gateway-orphan.txt').write_text(marker + '\n')
    for action in ('start', 'resume', 'replay', 'check'):
        log = directory / (action + '.log')
        with log.open('w') as out:
            result = subprocess.run([*cmd, 'orphan'], timeout=180, stdout=out, stderr=subprocess.STDOUT,
                                    env=dict(env, LAB_MARKER=marker, LAB_ACTION=action, LAB_TRACE=str(trace)))
        check(result.returncode == (73 if action == 'start' else 0), f'Unexpected {action} exit. See {log}')
        if action == 'start':
            time.sleep(2.8)
    lines = trace.read_text().splitlines()
    attempts = [line for line in lines if line.startswith('PLAN_DONE ')]
    check('HALT model-return-before-journal' in lines and 'PLAN pending' in lines, 'Missing recovery')
    check(len(attempts) == 2 and attempts[0] == attempts[1], 'Attempt changed on redelivery')
    check(lines.count('MODEL_REQUEST') == 3 and 'MODEL_REQUEST' not in lines[lines.index('PLAN completed'):],
          'Unexpected model calls on replay')
    check(lines[-1] == 'TAKEOVER 200 200', 'Unexpected takeover results')
    statuses = [int(value) for value in lines[-1].split()[1:]]
    report = dict(takeover=statuses,
                  modelCalls=lines.count('MODEL_REQUEST'), callsDuringReplayAndTakeover=0,
                  sameAttempt=True, additionalJournalEntries=0, unfinishedModels=0)
    (directory / 'summary.json').write_text(json.dumps(report, indent=2) + '\n')
    print('TAKEOVER', json.dumps(report), flush=True)
