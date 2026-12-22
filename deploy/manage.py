#!/usr/bin/env python3
"""Manage the existing local DocuMind installation without creating or removing volumes."""
import argparse
import json
import os
import shutil
import signal
import socket
import subprocess
import time
import sys
import urllib.request
from pathlib import Path

DEPLOY = Path(__file__).resolve().parent
ROOT = DEPLOY.parent
RUN = DEPLOY / 'run'
COMPOSE = ['docker', 'compose', '-p', 'documind-bench1000', '--env-file', str(DEPLOY / '.env'),
           '-f', str(DEPLOY / 'compose.yaml')]
JAR = 'documind-L4-app/target/documind-L4-app-0.0.1-SNAPSHOT.jar'
SUPERVISOR = [sys.executable, str(DEPLOY / 'manage.py'), 'supervise']
READER = ROOT / 'backend' / 'docreader'
PYTHON = str(READER / '.venv/bin/python')
APPS = {
    'docreader': (50051, None, 'grpc_server.py', [PYTHON, str(READER / 'grpc_server.py')]),
    'backend': (9090, '/api/documind/health/live', JAR,
                ['java', '-Xmx768m', '-jar', JAR, '--spring.config.location=file:../deploy/application.yml']),
    'frontend': (5181, '/', 'node_modules/vite/bin/vite.js',
                 ['node', 'node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', '5181', '--strictPort']),
}


def workdir(name):
    return READER if name == 'docreader' else ROOT / name


def reader_env():
    lines = (DEPLOY / '.env').read_text().splitlines()
    key = next((line.partition('=')[2].strip() for line in lines if line.startswith('DOCREADER_API_KEY=')), '')
    if not key:
        raise SystemExit('Missing DOCREADER_API_KEY in deploy/.env')
    path = str(DEPLOY / 'private/ocr/bin') + os.pathsep + os.environ.get('PATH', '')
    return {**os.environ, 'PATH': path, 'DOCREADER_API_KEY': key, 'DOCREADER_GRPC_HOST': '127.0.0.1',
            'DOCREADER_GRPC_PORT': str(APPS['docreader'][0])}


def pid(name):
    f = RUN / (name + '.pid')
    if not f.exists():
        return None
    n = int(f.read_text().strip())
    if n <= 1:
        raise SystemExit(f'Invalid PID in {f}')
    cmd = subprocess.run(['ps', '-p', str(n), '-o', 'command='], capture_output=True, text=True).stdout
    if not cmd.strip():
        return None
    if name == 'backend' and ' '.join(SUPERVISOR[1:]) in cmd:
        return n
    if ' '.join(APPS[name][3][1:]) not in cmd:
        raise SystemExit(f'{name} PID {n} belongs to a different process. Check {f}.')
    return n


def ready(name):
    port, path, *_ = APPS[name]
    if name == 'docreader':
        try:
            return subprocess.run([PYTHON, str(DEPLOY / 'check_reader.py')], cwd=READER,
                                  env=reader_env(), timeout=6, stderr=subprocess.DEVNULL).returncode == 0
        except (OSError, subprocess.TimeoutExpired):
            return False
    try:
        with urllib.request.urlopen(f'http://127.0.0.1:{port}{path}', timeout=2) as r:
            return r.status == 200
    except OSError:
        return False


def preflight():
    if not (DEPLOY / '.env').is_file():
        raise SystemExit('Missing deploy/.env. See deploy/.env.example.')
    reader_env()
    for name, (port, _, artifact, cmd) in APPS.items():
        if not shutil.which(cmd[0]) or not (workdir(name) / artifact).exists():
            raise SystemExit(f'Build {name} first. See deploy/README.md.')
        if not pid(name):
            with socket.socket() as probe:
                if probe.connect_ex(('127.0.0.1', port)) == 0:
                    raise SystemExit(f'Port {port} already in use. Refusing to replace its owner.')
    for suffix in ('postgres', 'redis', 'rustfs', 'rmq-namesrv', 'rmq-broker'):
        container = 'documind-bench-' + suffix
        details = json.loads(subprocess.check_output(['docker', 'inspect', container]))[0]
        if details['Config']['Labels'].get('com.docker.compose.project') != 'documind-bench1000':
            raise SystemExit(f'Unexpected Compose project for {container}')
        if suffix in ('postgres', 'redis', 'rustfs'):
            expected = f'documind-bench1000_bench_{suffix}_data'
            if expected not in {m.get('Name') for m in details['Mounts']}:
                raise SystemExit(f'{container} must use the existing volume {expected}')


def start():
    preflight()
    RUN.mkdir(exist_ok=True, mode=0o700)
    subprocess.run(COMPOSE + ['start', '--wait', '--wait-timeout', '100'], check=True)
    for name, (port, _, _, cmd) in APPS.items():
        log = RUN / (name + '.log')
        if not pid(name):
            env = os.environ.copy()
            if name == 'docreader':
                env = reader_env()
            elif name == 'frontend':
                env['API_ORIGIN'] = 'http://127.0.0.1:9090'
            elif name == 'backend':
                cmd = SUPERVISOR
            with log.open('ab') as out:
                child = subprocess.Popen(cmd, cwd=workdir(name), env=env, start_new_session=True,
                                         stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT)
            (RUN / (name + '.pid')).write_text(str(child.pid))
        for _ in range(120):
            if not pid(name):
                raise SystemExit(f'{name} exited during startup. Check {log}.')
            if ready(name):
                print(f'{name} ready on 127.0.0.1:{port}', flush=True)
                break
            time.sleep(0.5)
        else:
            raise SystemExit(f'{name} failed to start. Check {log}.')


def stop_apps():
    for name in reversed(APPS):
        n = pid(name)
        if n:
            os.kill(n, signal.SIGTERM)
            for _ in range(120):
                if not pid(name):
                    break
                time.sleep(0.5)
            else:
                raise SystemExit(f'{name} still running. Dependencies left online.')
        (RUN / (name + '.pid')).unlink(missing_ok=True)


if __name__ == '__main__':
    os.umask(0o077)
    if sys.argv[1:] == ['supervise']:
        from supervisor import supervise
        supervise(DEPLOY / 'private', APPS['backend'][3], lambda: ready('backend'))
        sys.exit(0)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['start', 'status', 'restart', 'stop'])
    action = parser.parse_args().action
    if action == 'status':
        subprocess.run(COMPOSE + ['ps', '-a'], check=True)
        for name in APPS:
            print(name, 'PID', pid(name), 'ready' if ready(name) else 'unavailable')
    else:
        if action in ('stop', 'restart'):
            stop_apps()
        if action == 'stop':
            subprocess.run(COMPOSE + ['stop', '-t', '40'], check=True)
        else:
            start()
