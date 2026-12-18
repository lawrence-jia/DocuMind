#!/usr/bin/env python3
"""Publish the frozen DM200 corpus through the DocuMind document API."""
import fcntl
import hashlib
import http.client
import json
import secrets
import subprocess
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
DATA = HERE / "data/dm200"
COLLECTION = "dm200_bge_m3"
ALIAS = "bge-m3-1024"
MODEL = "BAAI/bge-m3"
BASE = "https://api.siliconflow.cn/v1"
DIM = 1024
MAX_IN_FLIGHT = 4
ENRICHMENT = {"summary": False, "questions": False, "autoTag": False}
LOCK = json.loads((HERE / "dm200.lock.json").read_text())


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def credential(name):
    for line in (HERE.parent / "deploy/.env").read_text().splitlines():
        if line.startswith(name + "=") and line.split("=", 1)[1]:
            return line.split("=", 1)[1]
    raise RuntimeError(f"Missing {name} in deploy/.env")


def sql(query):
    p = subprocess.run(["docker", "exec", "-i", "documind-bench-postgres", "psql", "-XqAt",
                        "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "documind_bench1000"],
                       input=query, text=True, capture_output=True)
    require(p.returncode == 0, p.stderr.splitlines()[0][:200] if p.stderr else "PostgreSQL error")
    return p.stdout.strip()


def corpus():
    parts = sorted((DATA / "upload").glob("*.md"))
    digest = hashlib.sha256()
    hashes = {}
    for i, p in enumerate(parts, 1):
        require(p.name == f"dm200_{i:03}.md" and not p.is_symlink(), "Unexpected DM200 file")
        body = p.read_bytes()
        digest.update(body)
        hashes[p.name] = hashlib.sha256(body).hexdigest()
    require(len(parts) == LOCK["parts"] and digest.hexdigest() == LOCK["corpus_sha256"], "Corpus changed")
    return hashes


def api(path, payload=None, token="", content_type="application/json"):
    conn = http.client.HTTPConnection("127.0.0.1", 9090, timeout=90)
    try:
        if isinstance(payload, dict):
            payload = json.dumps(payload).encode()
        conn.request("GET" if payload is None else "POST", "/api/documind" + path, payload,
                     {"Content-Type": content_type, "Authorization": token})
        result = json.load(conn.getresponse())
        require(str(result.get("code")) == "0", f"{path}: {str(result.get('message'))[:140]}")
        return result["data"]
    finally:
        conn.close()


def upload(kb, name, token):
    boundary = secrets.token_hex(16)
    fields = {"sourceType": "file", "chunkStrategy": "heading",
              "chunkConfig": '{"chunkSize":4096,"overlapSize":0}'}
    body = b"".join(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
                    for k, v in fields.items())
    body += (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
             'Content-Type: text/markdown\r\n\r\n').encode()
    body += (DATA / "upload" / name).read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    api(f"/knowledge-base/{kb}/docs/upload", body, token, "multipart/form-data; boundary=" + boundary)


def knowledge_base():
    value = sql(f"""SELECT json_build_array(id,embedding_model,vector_enabled,keyword_enabled,
                                           init_status,enrichment_config::jsonb)
                    FROM t_knowledge_base WHERE collection_name='{COLLECTION}' AND deleted=0;""")
    if not value:
        return None
    kb, model, enabled, lexical, state, enrichment = json.loads(value)
    require(str(kb).isdigit() and model == ALIAS and lexical and state == "ready"
            and enrichment == ENRICHMENT, "Check DM200 configuration")
    require(enabled, "DM200 requires vector and keyword indexes")
    return str(kb)


def documents(kb, expected):
    status = {}
    for line in sql(f"""SELECT json_build_array(doc_name,file_hash,status,chunk_strategy,chunk_config::jsonb)
                        FROM t_knowledge_document
                        WHERE kb_id='{kb}' AND deleted=0;""").splitlines():
        name, sha, state, strategy, config = json.loads(line)
        require(name not in status and expected.get(name) == sha, f"Unknown, changed or duplicated file: {name}")
        require(strategy == "heading" and config.get("chunkSize") == 4096 and config.get("overlapSize") == 0,
                f"Unexpected chunk strategy: {name}")
        require(state != "failed", f"Check document processing failure: {name}")
        status[name] = state
    return status


def main():
    expected = corpus()
    token = api("/auth/login", {"username": "admin", "password": credential("APP_ADMIN_PASSWORD")})["token"]
    settings = api("/admin/system/settings", token=token)
    active = {row["key"]: row["active"] for row in settings["items"]}
    require(active.get("ai.embedding.defaultModel") == ALIAS
            and active.get(f"ai.embedding.{ALIAS}.model") == MODEL
            and active.get(f"ai.embedding.{ALIAS}.dimension") == DIM
            and active.get(f"ai.embedding.{ALIAS}.url") == BASE
            and active.get(f"ai.embedding.{ALIAS}.enabled")
            and active.get(f"ai.embedding.{ALIAS}.apiKey"), "Check the active BGE-M3 settings")
    if not knowledge_base():
        api("/knowledge-base", {"name": "DM200", "collectionName": COLLECTION, "embeddingModel": ALIAS,
                                "vectorEnabled": True, "keywordEnabled": True,
                                "enrichmentConfig": json.dumps(ENRICHMENT)}, token)
    deadline = time.monotonic() + 10800
    while time.monotonic() < deadline:
        kb = knowledge_base()
        current = documents(kb, expected)
        running = sum(v != "completed" for v in current.values())
        if not running and len(current) == len(expected):
            print(f"Ready: {kb}, {len(current)} files")
            return
        missing = [name for name in expected if name not in current]
        for name in missing[:max(0, MAX_IN_FLIGHT - running)]:
            upload(kb, name, token)
            print("Submitted", name, flush=True)
        time.sleep(3)
    raise RuntimeError("Import timed out; rerun to resume")


if __name__ == "__main__":
    state = HERE / "results/dm200"
    state.mkdir(parents=True, exist_ok=True)
    with (state / "run.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            main()
        except BlockingIOError:
            raise SystemExit("DM200 import already running") from None
        except RuntimeError as error:
            raise SystemExit(str(error)) from None
