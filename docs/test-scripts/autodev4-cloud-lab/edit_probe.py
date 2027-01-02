"""Exercise actual model-selected edits and receipt recovery in three independent JVMs per window."""
import json
import subprocess
import time


def probe(env, work, project, restart_worker):
    before = 'export const increment = n => n - 1;\n'
    after = before.replace(' - ', ' + ')
    cmd = ['java', '-Xmx512m', '-cp', (project / 'build/cloud-lab.classpath').read_text(), 'lab.EditCrashProbeKt']
    report = []
    for window in ('reserved', 'written', 'confirmed'):
        directory = work / f'edit-{window}'
        directory.mkdir()
        trace = directory / 'trace.txt'
        source = work / 'fixtures' / f'agent-{window}.mjs'
        source.write_text(before)

        def test(expected, broken):
            if source.read_text() != expected:
                raise AssertionError(f'Unexpected source in {window}')
            # Never execute unverified model output.
            check = (f'import {{increment}} from "./{source.name}";'
                     'import assert from "node:assert/strict";'
                     'assert.equal(increment(4),5);assert.equal(increment(-1),0);')
            run = subprocess.run(['node', '--input-type=module', '-e', check], cwd=source.parent,
                                 capture_output=True, text=True, timeout=20)
            if broken:
                if run.returncode == 0 or '3 !== 5' not in run.stderr:
                    raise AssertionError('Missing expected red baseline')
            else:
                run.check_returncode()

        def invoke(action, expected):
            log = directory / (action + '.log')
            with log.open('w') as out:
                status = subprocess.run([*cmd, window], env=dict(env, LAB_TRACE=str(trace), LAB_ACTION=action),
                                        stdout=out, stderr=subprocess.STDOUT, timeout=180).returncode
            if status != expected:
                raise RuntimeError(f'{window} {action} expected exit {expected}, got {status}. See {log}')

        test(before, True)
        invoke('start', 73)
        start_time = time.monotonic()
        writes = int(window != 'reserved')
        test(after if writes else before, not writes)
        restart_worker()
        time.sleep(max(0, start_time + 2.8 - time.monotonic()))
        invoke('resume', 0)
        invoke('check', 0)
        test(after if writes else before, not writes)
        lines = trace.read_text().splitlines()
        confirmed = window == 'confirmed'
        outcome, host = ('COMPLETED', 'completed') if confirmed else ('UNKNOWN', 'pending')
        halt, = [i for i, line in enumerate(lines) if line.startswith('HALT ')]
        if (lines.count('WRITE_ATTEMPT') != 1 or lines.count('RESERVED') != 1 or lines.count('WRITE_DISPATCH') != writes or
                lines.count('WRITE_RETURN') != writes or lines.count('CONFIRMED') != int(confirmed) or
                lines.count('MODEL_REQUEST') != 1 + int(confirmed) or lines.count('VERIFY_ONLY') != 1 or
                lines.count('REPLAYED_TOOL_RESULT') != int(confirmed) or 'WRITE_DISPATCH' in lines[halt + 1:] or
                lines[-2:] != [f'OUTCOME {outcome}', f'STABLE {outcome} {host}']):
            raise AssertionError(lines)
        report.append(dict(window=window, writes=writes, writesOnRecovery=0, workerRestarted=True,
                           modelCalls=lines.count('MODEL_REQUEST'), callsOnRecovery=lines[halt + 1:].count('MODEL_REQUEST'),
                           nodePassed=bool(writes), workflow=outcome, hostSubmission=host,
                           toolResultReplayed=confirmed, stableAfterReopen=True))
        (work / 'edit-probe.json').write_text(json.dumps(report, indent=2) + '\n')
        print('EDIT', json.dumps(report[-1]), flush=True)
