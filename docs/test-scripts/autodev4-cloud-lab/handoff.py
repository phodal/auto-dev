#!/usr/bin/env python3
"""启动交接实验，或从本机及 SSH 隧道接入同一会话。"""
import argparse
from contextlib import closing
from http.client import HTTPConnection, HTTPException
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import time


SESSION = '/v1/sessions/handoff'
TERMINAL = {'COMPLETED', 'CANCELLED', 'DENIED', 'TIMED_OUT', 'FAILED', 'UNKNOWN'}


def server_env():
    return {k: os.environ[k] for k in ('PATH', 'HOME', 'JAVA_HOME', 'LANG', 'TMPDIR', 'ANDROID_HOME',
                                      'ANDROID_SDK_ROOT') if k in os.environ}


def compile_lab(here, env):
    subprocess.run(['./gradlew', '--max-workers=3', '--console=plain', '--no-configuration-cache',
                    '-I', str(here / 'lab.init.gradle'), ':gateway:cloudLabClasspath'], cwd=here.parents[2], env=env, check=True)


def serve(args):
    here = Path(__file__).resolve().parent
    root = here.parents[2]
    with closing(HTTPConnection('127.0.0.1', args.model_port, timeout=10)) as http:
        http.request('GET', '/v1/models')
        response = http.getresponse()
        if response.status != 200 or args.model not in [m['id'] for m in json.load(response)['data']]:
            raise RuntimeError('请检查本机 oMLX 的模型名称、端口和访问权限')
    env = server_env()
    if not args.no_build:
        compile_lab(here, env)
    os.umask(0o077)
    directory = args.state_dir.resolve()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.stat().st_mode & 0o077:
        raise RuntimeError('请使用仅本人可读写的实验目录')
    token = directory / 'token'
    if not token.exists():
        with token.open('x') as out:
            out.write(secrets.token_urlsafe(32) + '\n')
    env.update(LAB_MODEL=args.model, LAB_MODEL_URL=f'http://127.0.0.1:{args.model_port}/v1',
               LAB_HTTP_PORT=str(args.port), LAB_BEARER=read_token(token), LAB_DB=str(directory / 'session.sqlite'),
               LAB_TRACE=str(directory / 'trace.txt'))
    print(f'仅向自己的其他终端安全传递此文件 {token}', flush=True)
    classpath = (root / 'build/cloud-lab.classpath').read_text().strip()
    os.execvpe('java', ['java', '-Xmx512m', '-cp', classpath, 'lab.HandoffServerKt'], env)


def read_token(path):
    if path.is_symlink() or not path.is_file():
        raise RuntimeError(f'找不到令牌文件 {path}，请检查服务是否已启动和 --state-dir 指向的目录')
    if path.stat().st_mode & 0o077:
        raise RuntimeError('令牌文件仅应允许本人读取，请检查文件权限')
    value = path.read_text().strip()
    if not re.fullmatch(r'[a-zA-Z0-9_-]{43}', value):
        raise RuntimeError('令牌文件不完整')
    return value


def show(data):
    print(json.dumps(data, ensure_ascii=False), flush=True)


def messages(event):
    entries = event.get('entries', []) or [op['entry'] for op in event.get('ops', []) if 'entry' in op]
    for entry in entries:
        message = entry.get('message')
        if message and message['role'] in ('user', 'assistant'):
            content = message['content']
            text = content if isinstance(content, str) else ''.join(
                block['text'] for block in content if block['type'] == 'text')
            yield {'role': message['role'], 'text': text}


def events(response):
    fields = {}
    for raw in response:
        line = raw.decode().rstrip('\r\n')
        if not line:
            if 'data' in fields:
                data = json.loads(fields['data'])
                yield {'cursor': fields['id'], 'kind': 'snapshot' if 'entries' in data else 'delta',
                       'messages': list(messages(data))}
            fields = {}
        else:
            key, _, value = line.partition(':')
            fields[key] = value.lstrip()
    raise RuntimeError('订阅已断开，可用最后一个游标加 --after 重新连接')


def client(args):
    headers = {'Authorization': 'Bearer ' + read_token(args.state_dir / 'token')}

    def request(path, body=None, timeout=10):
        # Connect only to the local gateway or tunnel. Never forward the bearer on redirects.
        with closing(HTTPConnection('127.0.0.1', args.port, timeout=timeout)) as http:
            if body is None:
                http.request('GET', SESSION + path, headers=headers)
            else:
                http.request('POST', SESSION + path, json.dumps(body).encode(),
                             {**headers, 'Content-Type': 'application/json'})
            response = http.getresponse()
            if response.status not in (200, 202):
                raise RuntimeError(f'HTTP {response.status} {response.reason}')
            if path == '/watch':
                for event in events(response):
                    show(event)
                    if args.once:
                        return
            if path.endswith('/decision') and body is not None:
                return {'decision': response.read().decode()}
            return json.load(response)

    if args.action == 'watch':
        headers['Accept'] = 'text/event-stream'
        if args.after:
            headers['Last-Event-ID'] = args.after
        return request('/watch', timeout=None)
    path = '/submissions/' + args.request
    if args.action == 'submit':
        show(request('/submissions', {'requestId': args.request, 'text': args.text}))
    elif args.action in ('approve', 'deny'):
        show(request(path + '/decision', {'id': 'handoff-decision', 'approved': args.action == 'approve'}))
    elif args.action == 'status':
        show(request(path))
    else:
        deadline = time.monotonic() + args.timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RuntimeError('客户端等待超时，服务端请求仍可查询')
            try:
                view = request(path, timeout=min(10, remaining))
            except (socket.timeout, TimeoutError):
                raise RuntimeError('客户端等待超时，服务端请求仍可查询') from None
            if view['status'] in TERMINAL or (args.waiting and view['status'] == 'WAITING'):
                show(view)
                return 0 if view['status'] == ('WAITING' if args.waiting else 'COMPLETED') else 1
            if time.monotonic() >= deadline:
                show(view)
                raise RuntimeError('客户端等待超时，服务端请求仍可查询')
            time.sleep(min(.25, max(0, deadline - time.monotonic())))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state-dir', type=Path, default=Path('build/handoff-lab'), help='服务端数据或客户端令牌所在目录')
    parser.add_argument('--port', type=int, default=18080, help='本机网关或 SSH 转发端口')
    commands = parser.add_subparsers(dest='action', required=True)
    server = commands.add_parser('serve', help='在 AutoDev 4 仓库中编译并启动服务')
    server.add_argument('--no-build', action='store_true', help=argparse.SUPPRESS)
    server.add_argument('--model', default='Qwen4-35B-A3B-oQ4e-mtp')
    server.add_argument('--model-port', type=int, default=18001)
    watch = commands.add_parser('watch', help='订阅已提交的对话')
    watch.add_argument('--after', help='从已有的 seq:revision 游标续看')
    watch.add_argument('--once', action='store_true', help='收到一次事件后退出')
    for action, help_text in [('submit', '提交一条请求'), ('status', '查询状态和已归档的回答'),
                              ('approve', '批准等待中的请求'), ('deny', '拒绝等待中的请求'),
                              ('wait', '等待请求结束或进入审批状态')]:
        command = commands.add_parser(action, help=help_text)
        command.add_argument('request', help='同一会话内的稳定请求 ID')
        if action == 'submit':
            command.add_argument('text')
        if action == 'wait':
            command.add_argument('--waiting', action='store_true', help='等待进入审批状态')
            command.add_argument('--timeout', type=int, default=180)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535 or not 1 <= getattr(args, 'model_port', 1) <= 65535:
        parser.error('端口必须在 1 到 65535 之间')
    if hasattr(args, 'request') and not re.fullmatch(r'[A-Za-z0-9_-]{1,128}', args.request):
        parser.error('请求 ID 使用 1 到 128 个英文字母、数字、下划线或短横线')
    if getattr(args, 'after', None) is not None and not re.fullmatch(r'[0-9]+:[0-9]+', args.after):
        parser.error('游标格式应为 seq:revision')
    if getattr(args, 'timeout', 1) <= 0:
        parser.error('超时秒数应大于 0')
    return serve(args) if args.action == 'serve' else client(args)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except (OSError, HTTPException, RuntimeError, ValueError) as error:
        sys.exit(str(error))
