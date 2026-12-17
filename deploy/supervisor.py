"""Run one local JVM. Only a revision marker can request a configuration change."""
import json
import os
import signal
import subprocess
import tempfile
import time
from pathlib import Path


def replace(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data)
        tmp.flush()
        os.fsync(tmp.fileno())
    os.replace(tmp.name, path)


def supervise(directory: Path, command, ready):
    directory.mkdir(mode=0o700, exist_ok=True)
    directory.chmod(0o700)
    active, pending, request, backup, failed = (directory / name for name in
        ('active.json', 'pending.json', 'apply.request', 'previous.json', 'rolled-back'))
    stopping = False

    def shutdown(*_):
        nonlocal stopping
        stopping = True

    def start():
        return subprocess.Popen(command, env={**os.environ, 'DOCUMIND_MANAGED': 'true'})

    def stop():
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=45)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()

    def rollback():
        if backup.exists():
            os.replace(backup, active)
        failed.touch()
        request.unlink(missing_ok=True)

    signal.signal(signal.SIGTERM, shutdown)
    signal.signal(signal.SIGINT, shutdown)
    # A previous supervisor may have stopped between swapping files and confirming readiness.
    if backup.exists():
        if request.exists():
            rollback()
        else:
            backup.unlink()
    child = start()
    try:
        while not stopping and child.poll() is None:
            time.sleep(0.5)
            if not request.exists() or stopping:
                continue
            try:
                payload = pending.read_bytes()
                if json.loads(payload)['revision'] != json.loads(request.read_bytes()):
                    raise ValueError('settings revision mismatch')
            except (OSError, ValueError, KeyError):
                rollback()
                continue
            time.sleep(1)  # let the control request finish before graceful shutdown
            stop()
            if stopping:
                break
            replace(backup, active.read_bytes() if active.exists() else b'{"revision":"initial","overrides":{}}')
            replace(active, payload)
            child = start()
            deadline = time.monotonic() + 75
            while not stopping and child.poll() is None and time.monotonic() < deadline:
                if ready():
                    pending.unlink(missing_ok=True)
                    request.unlink(missing_ok=True)
                    backup.unlink(missing_ok=True)
                    break
                time.sleep(0.5)
            else:
                stop()
                rollback()
                if not stopping:
                    print('Backend startup failed. Restoring the previous settings.', flush=True)
                    child = start()
    finally:
        stop()
