#!/usr/bin/env python3
"""Ingest the frozen DM200 corpus into local WeKnora using default chunking and synced SiliconFlow BGE-M3."""
from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import requests

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import BASE, DATA, DIM, LOCK, MODEL, corpus, require  # noqa: E402

WEKNORA_BASE_URL = "http://127.0.0.1:8080/api/v1"
WEKNORA_CFG_PATH = HERE / "weknora.local.json"
CHAT_MODEL_NAME = "workbuddy/deepseek-v4.1-flash"
RERANK_MODEL_NAME = "BAAI/bge-reranker-v2-m3"
DEFAULT_KB_NAME = "DM200"

WEKNORA_DEFAULT_CHUNKING = {
    "strategy": "auto",
    "chunk_size": 2048,
    "chunk_overlap": 0,
    "separators": ["\n\n", "\n", "。", "！", "？", ";", "；"],
    "enable_multimodal": False,
}

UPLOAD_PROCESS_OVERRIDE = {
    "summary_enabled": False,
    "graph_enabled": False,
    "enable_multimodel": False,
    "question_generation_config": {"enabled": False},
}


def wk_sql(query: str) -> str:
    p = subprocess.run(
        [
            "docker",
            "exec",
            "-i",
            "WeKnora-postgres",
            "psql",
            "-XqAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "WeKnora",
        ],
        input=query,
        text=True,
        capture_output=True,
    )
    require(p.returncode == 0, p.stderr.splitlines()[0][:240] if p.stderr else "WeKnora PostgreSQL error")
    return p.stdout.strip()


def load_weknora_credentials() -> Tuple[str, str, str]:
    require(WEKNORA_CFG_PATH.is_file(), "Missing evaluation/weknora.local.json. See evaluation/README.md")
    cfg = json.loads(WEKNORA_CFG_PATH.read_text(encoding="utf-8"))
    wk = cfg.get("weknora") or {}
    base_url = str(wk.get("base_url") or WEKNORA_BASE_URL).rstrip("/")
    email = str(wk.get("email") or "eval@local.dev")
    password = str(wk.get("password") or "")
    require(bool(password), f"Missing WeKnora password in {WEKNORA_CFG_PATH}")
    return base_url, email, password


def weknora_login(base_url: str, email: str, password: str) -> str:
    resp = requests.post(
        f"{base_url}/auth/login",
        json={"email": email, "password": password},
        timeout=30,
    )
    resp.raise_for_status()
    payload = resp.json()
    token = payload.get("token") or (payload.get("data") or {}).get("token")
    require(bool(token), f"WeKnora login failed: {payload}")
    return str(token)


def list_models(session: requests.Session, base_url: str) -> List[Dict[str, Any]]:
    resp = session.get(f"{base_url}/models", timeout=30)
    resp.raise_for_status()
    return resp.json().get("data") or []


def resolve_synced_models(session: requests.Session, base_url: str) -> Dict[str, Dict[str, Any]]:
    models = list_models(session, base_url)
    found: Dict[str, Dict[str, Any]] = {}
    for m in models:
        mtype = m.get("type")
        name = m.get("name")
        params = m.get("parameters") or {}
        if mtype == "Embedding" and name == MODEL and params.get("provider") == "siliconflow":
            found["embedding"] = m
        elif mtype == "Rerank" and name == RERANK_MODEL_NAME and params.get("provider") == "siliconflow":
            found["rerank"] = m
        elif mtype == "KnowledgeQA" and name == CHAT_MODEL_NAME:
            found["chat"] = m

    require("embedding" in found, f"Synced SiliconFlow Embedding {MODEL} not found in WeKnora")
    require("rerank" in found, f"Synced SiliconFlow Rerank {RERANK_MODEL_NAME} not found in WeKnora")
    require("chat" in found, f"Synced Chat {CHAT_MODEL_NAME} not found in WeKnora")

    emb_dim = ((found["embedding"].get("parameters") or {}).get("embedding_parameters") or {}).get("dimension")
    require(emb_dim == DIM, f"Expected WeKnora Embedding dim={DIM}, got {emb_dim}")
    emb_url = (found["embedding"].get("parameters") or {}).get("base_url")
    require(emb_url == BASE, f"Expected WeKnora Embedding base_url={BASE}, got {emb_url}")
    return found


def find_or_create_kb(
    session: requests.Session,
    base_url: str,
    kb_name: str,
    embedding_model_id: str,
    summary_model_id: str,
) -> Dict[str, Any]:
    resp = session.get(f"{base_url}/knowledge-bases", timeout=30)
    resp.raise_for_status()
    for kb in resp.json().get("data") or []:
        if kb.get("name") == kb_name:
            require(
                kb.get("embedding_model_id") == embedding_model_id,
                f"Existing WeKnora KB '{kb_name}' uses embedding_model_id={kb.get('embedding_model_id')}, expected {embedding_model_id}",
            )
            return kb

    body = {
        "name": kb_name,
        "type": "document",
        "description": "DocuMind DM200 benchmark corpus (24,265 passages across 47 markdown files)",
        "embedding_model_id": embedding_model_id,
        "summary_model_id": summary_model_id,
        "chunking_config": WEKNORA_DEFAULT_CHUNKING,
        "indexing_strategy": {
            "vector_enabled": True,
            "keyword_enabled": True,
            "graph_enabled": False,
            "wiki_enabled": False,
        },
        "question_generation_config": {"enabled": False},
        "extract_config": {"enabled": False},
        "auto_tag_config": {"enabled": False},
    }
    create_resp = session.post(f"{base_url}/knowledge-bases", json=body, timeout=30)
    create_resp.raise_for_status()
    data = create_resp.json().get("data") or {}
    require(bool(data.get("id")), f"Failed to create WeKnora KB '{kb_name}': {create_resp.text}")
    return data


def list_kb_knowledges(session: requests.Session, base_url: str, kb_id: str) -> List[Dict[str, Any]]:
    items: List[Dict[str, Any]] = []
    page = 1
    while True:
        resp = session.get(
            f"{base_url}/knowledge-bases/{kb_id}/knowledge",
            params={"page": page, "page_size": 100},
            timeout=30,
        )
        resp.raise_for_status()
        batch = resp.json().get("data") or []
        items.extend(batch)
        if len(batch) < 100:
            break
        page += 1
    return items


def delete_knowledge(session: requests.Session, base_url: str, knowledge_id: str) -> None:
    resp = session.delete(f"{base_url}/knowledge/{knowledge_id}", timeout=60)
    if resp.status_code not in (200, 204, 404):
        resp.raise_for_status()


def upload_one_file(base_url: str, token: str, kb_id: str, file_path: Path) -> str:
    headers = {"Authorization": f"Bearer {token}"}
    with file_path.open("rb") as f:
        resp = requests.post(
            f"{base_url}/knowledge-bases/{kb_id}/knowledge/file",
            headers=headers,
            files={"file": (file_path.name, f, "text/markdown")},
            data={
                "enable_multimodel": "false",
                "process_config": json.dumps(UPLOAD_PROCESS_OVERRIDE, ensure_ascii=False),
            },
            timeout=180,
        )
    if resp.status_code == 409:
        # Duplicate file name or hash already uploaded; caller reconciles via list_kb_knowledges
        return "DUPLICATE_409"
    resp.raise_for_status()
    data = resp.json().get("data") or {}
    kid = data.get("id")
    require(bool(kid), f"Upload missing knowledge id for {file_path.name}: {resp.text[:300]}")
    return str(kid)


def inspect_weknora_kb_db(kb_id: str) -> Dict[str, Any]:
    raw = wk_sql(
        f"""
        SELECT json_build_object(
            'completed_docs', (SELECT count(*) FROM knowledges WHERE knowledge_base_id='{kb_id}' AND deleted_at IS NULL AND parse_status='completed'),
            'total_docs', (SELECT count(*) FROM knowledges WHERE knowledge_base_id='{kb_id}' AND deleted_at IS NULL),
            'failed_docs', (SELECT count(*) FROM knowledges WHERE knowledge_base_id='{kb_id}' AND deleted_at IS NULL AND parse_status='failed'),
            'chunk_count', (SELECT count(*) FROM chunks WHERE knowledge_base_id='{kb_id}' AND deleted_at IS NULL AND is_enabled=true),
            'embedding_count', (SELECT count(*) FROM embeddings WHERE knowledge_base_id='{kb_id}' AND is_enabled=true),
            'embedding_dims', (SELECT coalesce(json_agg(DISTINCT dimension), '[]'::json) FROM embeddings WHERE knowledge_base_id='{kb_id}' AND is_enabled=true)
        );
        """
    )
    return json.loads(raw)


def main() -> None:
    parser = argparse.ArgumentParser(description="Ingest frozen DM200 corpus into WeKnora.")
    parser.add_argument("--kb-name", default=DEFAULT_KB_NAME, help="Target WeKnora KB name (default: DM200)")
    parser.add_argument("--concurrency", type=int, default=1, help="Max concurrent uploads/in-flight files")
    parser.add_argument("--min-interval", type=float, default=32.0, help="Min seconds between file starts to respect SiliconFlow TPM")
    parser.add_argument("--poll-sec", type=float, default=3.0, help="Status polling interval")
    args = parser.parse_args()

    expected_hashes = corpus()
    base_url, email, password = load_weknora_credentials()
    token = weknora_login(base_url, email, password)
    sess = requests.Session()
    sess.headers["Authorization"] = f"Bearer {token}"

    models = resolve_synced_models(sess, base_url)
    kb = find_or_create_kb(
        sess,
        base_url,
        args.kb_name,
        embedding_model_id=str(models["embedding"]["id"]),
        summary_model_id=str(models["chat"]["id"]),
    )
    kb_id = str(kb["id"])
    print(f"WeKnora KB '{args.kb_name}' id={kb_id} embedding={models['embedding']['id']}", flush=True)

    # Clean up any previously failed items (e.g. transient 429) so they get retried cleanly
    existing_items = list_kb_knowledges(sess, base_url, kb_id)
    cleaned_failed = 0
    for it in existing_items:
        if it.get("parse_status") == "failed":
            print(f"  deleting prior failed item {it.get('file_name')} ({it.get('id')})", flush=True)
            delete_knowledge(sess, base_url, str(it["id"]))
            cleaned_failed += 1
    if cleaned_failed:
        time.sleep(2.0)
        existing_items = list_kb_knowledges(sess, base_url, kb_id)

    completed_names = {
        str(it.get("file_name") or it.get("title") or "")
        for it in existing_items
        if it.get("parse_status") == "completed"
    }
    in_flight_names = {
        str(it.get("file_name") or it.get("title") or "")
        for it in existing_items
        if it.get("parse_status") not in ("completed", "failed")
    }
    to_upload: List[Path] = [
        DATA / "upload" / fname
        for fname in sorted(expected_hashes.keys())
        if fname not in completed_names and fname not in in_flight_names
    ]

    print(
        f"DM200 files: total={LOCK['parts']}, completed={len(completed_names)}, "
        f"in_flight={len(in_flight_names)}, to_upload={len(to_upload)}, concurrency={args.concurrency}",
        flush=True,
    )

    t0 = time.time()
    last_start_mono: Optional[float] = None
    batch_size = max(1, min(4, int(args.concurrency)))

    def wait_until_settled(target_files: List[str]) -> List[Dict[str, Any]]:
        while True:
            cur_items = list_kb_knowledges(sess, base_url, kb_id)
            by_fn = {str(it.get("file_name") or it.get("title") or ""): it for it in cur_items}
            failed_rows = [by_fn[fn] for fn in target_files if fn in by_fn and by_fn[fn].get("parse_status") == "failed"]
            if failed_rows:
                return failed_rows
            if all(fn in by_fn and by_fn[fn].get("parse_status") == "completed" for fn in target_files):
                return []
            time.sleep(args.poll_sec)

    # First wait for any already in-flight items
    if in_flight_names:
        failed_rows = wait_until_settled(sorted(in_flight_names))
        if failed_rows:
            for fr in failed_rows:
                delete_knowledge(sess, base_url, str(fr["id"]))
                to_upload.append(DATA / "upload" / str(fr.get("file_name")))

    i = 0
    retry_counts: Dict[str, int] = {}
    while i < len(to_upload):
        batch = to_upload[i : i + batch_size]
        if last_start_mono is not None and args.min_interval > 0:
            elapsed = time.monotonic() - last_start_mono
            if elapsed < args.min_interval:
                wait_s = args.min_interval - elapsed
                print(f"  pacing {wait_s:.1f}s for SiliconFlow TPM...", flush=True)
                time.sleep(wait_s)

        last_start_mono = time.monotonic()
        with ThreadPoolExecutor(max_workers=batch_size) as ex:
            futs = {ex.submit(upload_one_file, base_url, token, kb_id, p): p.name for p in batch}
            for fut in as_completed(futs):
                fname = futs[fut]
                kid = fut.result()
                print(f"  uploaded {fname} -> id={kid}", flush=True)

        batch_names = [p.name for p in batch]
        failed_rows = wait_until_settled(batch_names)
        if failed_rows:
            rate_limited = any("429" in str(fr.get("error_message") or "") for fr in failed_rows)
            for fr in failed_rows:
                fn = str(fr.get("file_name") or fr.get("title") or "")
                err_msg = str(fr.get("error_message") or "")
                retry_counts[fn] = retry_counts.get(fn, 0) + 1
                if not rate_limited or retry_counts[fn] > 5:
                    raise RuntimeError(f"WeKnora parse failed permanently: {fr}")
                print(f"  429 TPM limit on {fn} (retry {retry_counts[fn]}/5): deleting and cooling down 65s... ({err_msg[:100]})", flush=True)
                delete_knowledge(sess, base_url, str(fr["id"]))
            # Retry only the failed ones (keep succeeded ones completed)
            failed_set = {str(fr.get("file_name") or fr.get("title") or "") for fr in failed_rows}
            succeeded_in_batch = [p for p in batch if p.name not in failed_set]
            failed_paths = [p for p in batch if p.name in failed_set]
            to_upload = to_upload[:i] + succeeded_in_batch + failed_paths + to_upload[i + batch_size :]
            i += len(succeeded_in_batch)
            time.sleep(65.0)
            last_start_mono = None
            continue

        i += len(batch)
        cur_items = list_kb_knowledges(sess, base_url, kb_id)
        done_cnt = sum(1 for it in cur_items if it.get("parse_status") == "completed")
        print(f"  progress: {done_cnt}/{LOCK['parts']} completed ({time.time() - t0:.1f}s)", flush=True)

    # Final poll until all 47 reach completed
    while True:
        cur_items = list_kb_knowledges(sess, base_url, kb_id)
        failed = [it for it in cur_items if it.get("parse_status") == "failed"]
        if failed:
            raise RuntimeError(f"WeKnora parse failed: {failed[0]}")
        completed = [it for it in cur_items if it.get("parse_status") == "completed"]
        if len(completed) == LOCK["parts"]:
            break
        time.sleep(args.poll_sec)

    db_stats = inspect_weknora_kb_db(kb_id)
    require(db_stats["completed_docs"] == LOCK["parts"], f"Expected {LOCK['parts']} completed docs, got {db_stats}")
    require(db_stats["chunk_count"] > 0 and db_stats["embedding_count"] == db_stats["chunk_count"], f"Chunk/embedding count mismatch: {db_stats}")
    require(db_stats["embedding_dims"] == [DIM], f"Unexpected embedding dims: {db_stats['embedding_dims']}")

    print(
        f"WeKnora DM200 ingest verified: kb_id={kb_id}, docs={db_stats['completed_docs']}, "
        f"chunks={db_stats['chunk_count']}, embeddings={db_stats['embedding_count']}, dims={db_stats['embedding_dims']} "
        f"in {time.time() - t0:.1f}s",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
