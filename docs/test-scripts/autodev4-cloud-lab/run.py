#!/usr/bin/env python3
"""Exercise the production supervisor against a disposable database, local model and isolated worker."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.request

HERE = Path(__file__).resolve().parent


def port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def start(stack, command, output, number, env):
    log = stack.enter_context(output.open('w'))
    process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT, env=env)

    def stop():
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(5)

    stack.callback(stop)
    for _ in range(500):
        if process.poll() is not None:
            break
        try:
            with socket.create_connection(('127.0.0.1', number), timeout=.3):
                return stop
        except OSError:
            time.sleep(.1)
    raise RuntimeError(f'Server failed to start. See {output}')


def lease_race(env, work, project):
    folder = work / 'lease-race'
    folder.mkdir()
    trace = folder / 'trace.txt'
    cmd = ['java', '-Xmx256m', '-cp', (project / 'build/cloud-lab.classpath').read_text(), 'lab.LeaseRaceKt']
    race_env = dict(env, LAB_TRACE=str(trace))
    with contextlib.ExitStack() as stack:
        log = stack.enter_context((folder / 'race.log').open('w'))
        subprocess.run([*cmd, 'seed'], env=race_env, timeout=30, stdout=log, stderr=subprocess.STDOUT, check=True)
        racers = [stack.enter_context(subprocess.Popen([*cmd, name], env=race_env, stdout=log, stderr=subprocess.STDOUT))
                  for name in ('a', 'b')]
        try:
            if any(p.wait(timeout=30) for p in racers):
                raise RuntimeError(f'Lease race failed. See {folder / "race.log"}')
        finally:
            for process in racers:
                if process.poll() is None:
                    process.kill()
    lines = trace.read_text().splitlines()
    actors = dict(line.split() for line in lines)
    if (len(lines) != 5 or actors['WINNER'] != actors['STALE_RESULT_REJECTED'] or
            actors['WINNER'] == actors['LEASE_HELD'] or
            not actors['LEASE_HELD'] == actors['TAKEOVER'] == actors['TERMINAL_STABLE']):
        raise AssertionError(lines)
    print('LEASE RACE', actors, flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--project', type=Path, default=HERE.parents[2])
    ap.add_argument('--model', default='Qwen4-35B-A3B-oQ4e-mtp')
    ap.add_argument('--model-port', type=int, default=18001)
    ap.add_argument('--only', choices=['http', 'edit', 'lease'])
    args = ap.parse_args()
    project = args.project.resolve()
    if not (project / 'storage-postgres').is_dir():
        ap.error('Expected the root of the AutoDev 4 project')
    # The experiment never submits project source, credentials or shell commands to a model.
    model_url = f'http://127.0.0.1:{args.model_port}/v1'
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(model_url + '/models', timeout=10) as response:
        if args.model not in [x['id'] for x in json.load(response)['data']]:
            ap.error('Requested model is unavailable in the local oMLX instance')
    env = {k: v for k, v in os.environ.items() if k in ('PATH', 'HOME', 'JAVA_HOME', 'LANG', 'TMPDIR', 'ANDROID_HOME', 'ANDROID_SDK_ROOT')}
    subprocess.run(['./gradlew', '--max-workers=3', '--console=plain', '--no-configuration-cache',
                    '-I', str(HERE / 'lab.init.gradle'), ':gateway:cloudLabClasspath', ':worker:installDist'],
                   cwd=project, env=env, check=True)
    work = Path(tempfile.mkdtemp(prefix='cloud-lab-', dir=project / 'build'))
    files = work / 'fixtures'
    files.mkdir()
    print('OUTPUT', work, flush=True)
    with contextlib.ExitStack() as stack:
        db = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='adpg-')))
        dbport, wp = port(), port()
        password = secrets.token_hex(20)
        subprocess.run(['initdb', '--no-locale', '--encoding=UTF8', '--auth-host=scram-sha-256', '--auth-local=trust',
                        '--pwfile=/dev/stdin', '-D', str(db / 'pg'), '-U', 'autodev'], input=(password + '\n').encode(),
                       stdout=subprocess.DEVNULL, env=env, check=True)
        start(stack, ['postgres', '-D', str(db / 'pg'), '-p', str(dbport), '-h', '127.0.0.1', '-k', str(db)], work / 'postgres.log', dbport, env)
        subprocess.run(['createdb', '-U', 'autodev', '-h', '127.0.0.1', '-p', str(dbport), 'lab'], env=dict(env, PGPASSWORD=password), check=True)
        worker_env = dict(env, AUTODEV4_WORKER_TOKEN=secrets.token_hex(20))
        env.update(PGPASSWORD=password, LAB_PG=f'jdbc:postgresql://127.0.0.1:{dbport}/lab?user=autodev',
                   LAB_WORKER=f'http://127.0.0.1:{wp}', LAB_MODEL_URL=model_url, LAB_MODEL=args.model,
                   LAB_BEARER=secrets.token_hex(20),
                   AUTODEV4_WORKER_TOKEN=worker_env['AUTODEV4_WORKER_TOKEN'])
        worker_cmd = [str(project / 'worker/build/install/autodev4-worker/bin/autodev4-worker'), '--workspace', str(files),
                      '--host', '127.0.0.1', '--port', str(wp)]
        stop_worker = start(stack, worker_cmd, work / 'worker.log', wp, worker_env)
        worker_generation = 0

        def restart_worker():
            nonlocal stop_worker, worker_generation
            stop_worker()
            worker_generation += 1
            stop_worker = start(stack, worker_cmd, work / f'worker-{worker_generation}.log', wp, worker_env)

        if args.only in (None, 'lease'):
            lease_race(env, work, project)
        if args.only in (None, 'http'):
            from http_probe import probe
            probe(stack, env, work, project, port(), start)
        if args.only in (None, 'edit'):
            from edit_probe import probe
            probe(env, work, project, restart_worker)


if __name__ == '__main__':
    main()
