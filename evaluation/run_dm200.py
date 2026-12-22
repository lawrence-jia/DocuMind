#!/usr/bin/env python3
"""Formal DM200 evaluation runner against live DocuMind /api/documind/rag/v3/chat."""
from __future__ import annotations

import argparse
import fcntl
import hashlib
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
from collections import deque
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime
import math
from pathlib import Path
from typing import Any, Deque, Dict, List, Optional, Tuple

import requests

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import (  # noqa: E402
    ALIAS,
    BASE,
    COLLECTION,
    DATA,
    DIM,
    LOCK,
    MODEL,
    api,
    corpus,
    credential,
    knowledge_base,
    require,
    sql,
)

# A benchmark may target a freshly started backend on a handover port while the
# existing instance continues serving users.
BASE_URL = os.environ.get("DOCUMIND_BASE_URL", "http://127.0.0.1:9090/api/documind").rstrip("/")
RUN_MODE = "QUICK"
LOG_PATH = ROOT / "deploy" / "run" / "documind.log"
SENSITIVE_KEY_RE = re.compile(
    r"(apikey|api_key|password|secret|access_token|refresh_token|auth_token)",
    re.IGNORECASE,
)


def now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def git_info() -> Dict[str, Any]:
    def run_git(args: List[str]) -> str:
        p = subprocess.run(
            ["git", *args],
            cwd=str(ROOT),
            text=True,
            capture_output=True,
        )
        return p.stdout.strip() if p.returncode == 0 else ""

    status_lines = [line for line in run_git(["status", "--short"]).splitlines() if line.strip()]
    return {
        "head": run_git(["rev-parse", "HEAD"]),
        "branch": run_git(["rev-parse", "--abbrev-ref", "HEAD"]),
        "dirty": bool(status_lines),
        "status_short": status_lines,
        "diff_stat": run_git(["diff", "--stat"]),
    }


def redact_settings(settings_items: List[Dict[str, Any]]) -> Dict[str, Any]:
    redacted: Dict[str, Any] = {}
    for row in settings_items:
        key = str(row.get("key", ""))
        val = row.get("active")
        if SENSITIVE_KEY_RE.search(key):
            redacted[key] = "<REDACTED>" if val else ""
        else:
            redacted[key] = val
    return redacted


def verify_runtime_environment() -> Tuple[str, str, Dict[str, Any], Dict[str, Any]]:
    corpus()
    kb_id = knowledge_base()
    require(kb_id is not None, "DM200 knowledge base is not initialized")

    counts_raw = sql(
        f"""
        SET paradedb.planner_warnings=off;
        SELECT json_build_object(
            'fallback_policy', (SELECT fallback_policy FROM t_knowledge_base WHERE id='{kb_id}' AND deleted=0),
            'doc_count', (SELECT count(*) FROM t_knowledge_document WHERE kb_id='{kb_id}' AND deleted=0 AND status='completed'),
            'chunk_count', (SELECT count(*) FROM t_knowledge_chunk WHERE kb_id='{kb_id}' AND deleted=0 AND published AND enabled=1 AND chunk_type='text'),
            'vector_count', (SELECT count(*) FROM t_knowledge_vector WHERE collection_name='{COLLECTION}')
        );
        """
    )
    kb_stats = json.loads(counts_raw)
    require(kb_stats.get("fallback_policy") == "STRICT_ABSTAIN", "DM200 requires STRICT_ABSTAIN on the selected knowledge base")
    require(
        kb_stats["doc_count"] == LOCK["parts"]
        and kb_stats["chunk_count"] == kb_stats["vector_count"]
        and kb_stats["chunk_count"] > 0,
        f"Unexpected DM200 DB state: {kb_stats}",
    )

    password = credential("APP_ADMIN_PASSWORD")
    login_data = api("/auth/login", {"username": "admin", "password": password})
    token = str(login_data["token"])
    settings = api("/admin/system/settings", token=token)
    active = {row["key"]: row["active"] for row in settings["items"]}

    expected = {
        "rag.chat.retrievalDiagnosticsEnabled": True,
        "rag.chat.followUpEnabled": True,
        "rag.chat.maxOutputTokens": 16384,
        "rag.chat.feedbackKinds.question": False,
        "rag.chat.feedbackKinds.interval": False,
        "rag.chat.feedbackKinds.wiki": False,
        "rag.jev.enabled": True,
        "ai.embedding.defaultModel": ALIAS,
        f"ai.embedding.{ALIAS}.model": MODEL,
        f"ai.embedding.{ALIAS}.dimension": DIM,
        f"ai.embedding.{ALIAS}.url": BASE,
        "ai.rerank.defaultModel": "bge-reranker-v2-m3",
        "ai.rerank.bge-reranker-v2-m3.model": "BAAI/bge-reranker-v2-m3",
        "ai.chat.defaultModel": "deepseek-v4.1-flash",
    }
    for k, want in expected.items():
        got = active.get(k)
        require(got == want, f"Runtime setting mismatch for {k}: got {got!r}, expected {want!r}")
    require(
        active.get("ai.chat.deepseek-v4.1-flash.model") in ("workbuddy/deepseek-v4.1-flash", "workbuddy-ai/deepseek-v4.1-flash"),
        f"Runtime setting mismatch for ai.chat.deepseek-v4.1-flash.model: got {active.get('ai.chat.deepseek-v4.1-flash.model')!r}",
    )
    require(bool(active.get("rag.jev.model")), "rag.jev.model must be non-empty")
    require(
        active.get("rag.jev.protocol") in ("systemone", "openai-chat"),
        f"Unexpected rag.jev.protocol: {active.get('rag.jev.protocol')!r}",
    )

    return kb_id, token, kb_stats, redact_settings(settings["items"])


def load_dataset() -> Tuple[List[Dict[str, Any]], Dict[str, Any]]:
    manifest = json.loads((DATA / "manifest.json").read_text(encoding="utf-8"))
    dataset_path = DATA / "dataset.jsonl"
    sqlite_path = DATA / "dm200.sqlite"
    dataset_sha = sha256_file(dataset_path)
    require(
        dataset_sha == manifest["dataset_sha256"] == LOCK["dataset_sha256"],
        f"dataset.jsonl hash mismatch: {dataset_sha}",
    )
    rows: List[Dict[str, Any]] = []
    with dataset_path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    rows.sort(key=lambda r: int(r["qid"]))
    require(len(rows) == LOCK["questions"], f"Expected {LOCK['questions']} questions, got {len(rows)}")
    meta = {
        "manifest": manifest,
        "lock": LOCK,
        "dataset_jsonl_sha256": dataset_sha,
        "dm200_sqlite_sha256": sha256_file(sqlite_path),
    }
    return rows, meta


def read_latest_jsonl_by_qid(path: Path) -> Dict[int, Dict[str, Any]]:
    records: Dict[int, Dict[str, Any]] = {}
    if not path.exists():
        return records
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            records[int(obj["qid"])] = obj
    return records


def append_jsonl_locked(lock: threading.Lock, path: Path, obj: Dict[str, Any]) -> None:
    payload = json.dumps(obj, ensure_ascii=False) + "\n"
    with lock:
        with path.open("a", encoding="utf-8") as f:
            f.write(payload)
            f.flush()
            os.fsync(f.fileno())


def atomic_write_json(path: Path, data: Dict[str, Any]) -> None:
    tmp = path.with_suffix(f".tmp.{os.getpid()}")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def log_snapshot() -> Dict[str, Any]:
    if not LOG_PATH.exists():
        return {"exists": False, "size": 0, "inode": None}
    st = LOG_PATH.stat()
    return {"exists": True, "size": st.st_size, "inode": st.st_ino}


def query_task_row(task_id: Optional[str]) -> Optional[Dict[str, Any]]:
    if not task_id or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", task_id):
        return None
    raw = sql(
        f"""
        SELECT json_build_object(
            'status', status,
            'error_code', error_code,
            'error_message', error_message
        )
        FROM t_chat_task WHERE id='{task_id}';
        """
    )
    if not raw:
        return None
    return json.loads(raw)


def parse_node_extra(node: Dict[str, Any]) -> Dict[str, Any]:
    raw = node.get("extraData")
    if not raw:
        return {}
    if isinstance(raw, dict):
        return raw
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {"_raw": raw}
    except json.JSONDecodeError:
        return {"_raw": raw, "_parse_error": True}


def evaluate_trace_completeness(
    sse_status: str, run: Optional[Dict[str, Any]], nodes: List[Dict[str, Any]]
) -> Tuple[bool, Optional[str]]:
    if not run:
        return False, "trace_run_not_found"
    run_status = str(run.get("status") or "")
    if run_status == "RUNNING":
        return False, "trace_run_still_running"
    if sse_status != "SUCCESS":
        # Failed/cancelled tasks should at least have a terminal trace run if recorded.
        return True, None

    by_type: Dict[str, List[Dict[str, Any]]] = {}
    for node in nodes:
        by_type.setdefault(str(node.get("nodeType") or ""), []).append(node)

    # Keel owns retrieval and generation inside a single external Agent run. The
    # DocuMind trace therefore has an AGENT node instead of QUICK's RETRIEVAL /
    # PROMPT / LLM_PROVIDER chain.
    agent_nodes = by_type.get("AGENT", [])
    if agent_nodes:
        agent = agent_nodes[-1]
        if agent.get("status") != "SUCCESS":
            return False, f"agent_node_status_{agent.get('status')}"
        extra = agent.get("extra") or {}
        if not extra.get("runs"):
            return False, "agent_missing_run_id"
        return True, None

    ret_nodes = by_type.get("RETRIEVAL", [])
    if not ret_nodes:
        return False, "missing_retrieval_node"
    ret = ret_nodes[-1]
    if ret.get("status") != "SUCCESS":
        return False, f"retrieval_node_status_{ret.get('status')}"
    ret_extra = ret.get("extra") or {}
    if "stages" not in ret_extra or "positions" not in ret_extra:
        return False, "retrieval_missing_stages_or_positions"

    evidence_count = ret_extra.get("evidenceCount")
    if isinstance(evidence_count, int) and evidence_count > 0:
        prompt_nodes = by_type.get("PROMPT", [])
        if not prompt_nodes:
            return False, "missing_prompt_node_for_nonzero_evidence"
        prompt = prompt_nodes[-1]
        if prompt.get("status") != "SUCCESS":
            return False, f"prompt_node_status_{prompt.get('status')}"
        if "sent" not in (prompt.get("extra") or {}):
            return False, "prompt_missing_sent_citations"

    llm_nodes = by_type.get("LLM_PROVIDER", [])
    if not llm_nodes:
        return False, "missing_llm_provider_node"
    if llm_nodes[-1].get("status") == "RUNNING":
        return False, "llm_provider_node_still_running"

    return True, None


def fetch_trace_by_task_id(
    session: requests.Session,
    token: str,
    task_id: str,
    sse_status: str,
    trace_timeout: float,
) -> Dict[str, Any]:
    headers = {"Authorization": token}
    t0 = time.perf_counter()
    deadline = t0 + trace_timeout
    run_summary: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None
    last_err: Optional[str] = None

    while time.perf_counter() <= deadline:
        try:
            q = urllib.parse.urlencode({"taskId": task_id, "current": 1, "size": 5})
            resp = session.get(f"{BASE_URL}/rag/traces/runs?{q}", headers=headers, timeout=15)
            if resp.status_code == 200:
                body = resp.json()
                if str(body.get("code")) == "0":
                    records = (body.get("data") or {}).get("records") or []
                    matched = [r for r in records if str(r.get("taskId") or "") == task_id]
                    if matched:
                        run_summary = matched[0]
                        trace_id = str(run_summary.get("traceId") or "")
                        if str(run_summary.get("status") or "") != "RUNNING":
                            break
                else:
                    last_err = f"trace_list_code_{body.get('code')}: {body.get('message')}"
            else:
                last_err = f"trace_list_http_{resp.status_code}"
        except Exception as exc:
            last_err = f"trace_list_exc: {exc}"
        time.sleep(0.25)

    if not trace_id:
        return {
            "trace_id": None,
            "trace_status": str((run_summary or {}).get("status") or "MISSING"),
            "trace_complete": False,
            "trace_wait_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            "trace_missing_reason": last_err or "trace_run_not_found_before_timeout",
            "run": run_summary,
            "nodes": [],
        }

    detail_run: Optional[Dict[str, Any]] = run_summary
    nodes: List[Dict[str, Any]] = []
    complete = False
    reason: Optional[str] = None

    for attempt in range(4):
        try:
            resp = session.get(f"{BASE_URL}/rag/traces/runs/{trace_id}", headers=headers, timeout=15)
            if resp.status_code == 200:
                body = resp.json()
                if str(body.get("code")) == "0":
                    data = body.get("data") or {}
                    detail_run = data.get("run") or detail_run
                    raw_nodes = data.get("nodes") or []
                    nodes = []
                    for n in raw_nodes:
                        node_copy = dict(n)
                        node_copy["extra"] = parse_node_extra(node_copy)
                        nodes.append(node_copy)
                    complete, reason = evaluate_trace_completeness(sse_status, detail_run, nodes)
                    if complete:
                        break
                else:
                    reason = f"trace_detail_code_{body.get('code')}: {body.get('message')}"
            else:
                reason = f"trace_detail_http_{resp.status_code}"
        except Exception as exc:
            reason = f"trace_detail_exc: {exc}"
        if attempt < 3:
            time.sleep(0.5)

    return {
        "trace_id": trace_id,
        "trace_status": str((detail_run or {}).get("status") or "UNKNOWN"),
        "trace_complete": complete,
        "trace_wait_ms": round((time.perf_counter() - t0) * 1000.0, 2),
        "trace_missing_reason": reason if not complete else None,
        "run": detail_run,
        "nodes": nodes,
    }


def classify_failure(
    http_status: Optional[int],
    error_message: Optional[str],
    task_row: Optional[Dict[str, Any]],
    default_cat: str,
) -> str:
    if http_status == 429:
        return "rate_limited"
    err_code = str((task_row or {}).get("error_code") or "").upper()
    if err_code == "TIMEOUT":
        return "timeout"
    if err_code == "GENERATION_FAILED":
        return "model_or_retrieval_error"
    if err_code:
        return err_code.lower()
    msg = (error_message or "").lower()
    if "timeout" in msg or "timed out" in msg or "超时" in msg:
        return "timeout"
    if "429" in msg or "rate" in msg or "繁忙" in msg:
        return "rate_limited"
    return default_cat


def execute_one_question(
    item: Dict[str, Any],
    kb_id: str,
    token: str,
    run_id: str,
    request_timeout: float,
    trace_timeout: float,
) -> Tuple[Dict[str, Any], Dict[str, Any], List[Dict[str, Any]]]:
    qid = int(item["qid"])
    request_id = f"dm200-{run_id}-q{qid:03d}-{uuid.uuid4().hex[:8]}"
    started_at = now_iso()
    t_start = time.perf_counter()
    wall_deadline = t_start + request_timeout

    session = requests.Session()
    req_body = {
        "question": item["question"],
        "kbIds": [kb_id],
        "conversationId": None,
        "requestId": request_id,
    }
    if RUN_MODE == "AGENT":
        req_body["mode"] = "AGENT"
    headers = {
        "Authorization": token,
        "Accept": "text/event-stream",
        "Content-Type": "application/json",
        "Connection": "close",
    }

    http_status: Optional[int] = None
    conversation_id: Optional[str] = None
    task_id: Optional[str] = None
    message_id: Optional[str] = None
    terminal_event: Optional[str] = None
    status = "FAILED"
    failure_category: Optional[str] = None
    error_message: Optional[str] = None
    client_ttft_ms: Optional[float] = None
    answer_parts: List[str] = []
    sources: List[Dict[str, Any]] = []
    progress_events: List[Dict[str, Any]] = []
    sse_parse_errors: List[str] = []

    def handle_event(ev_name: str, data_lines: List[str]) -> None:
        nonlocal conversation_id, task_id, message_id, terminal_event
        nonlocal status, failure_category, error_message, client_ttft_ms, sources
        if not data_lines:
            return
        raw = "\n".join(data_lines)
        data_lines.clear()
        try:
            data = json.loads(raw)
        except json.JSONDecodeError as exc:
            sse_parse_errors.append(f"event={ev_name} json_err={exc}: {raw[:160]}")
            return

        if ev_name == "meta":
            conversation_id = data.get("conversationId") or conversation_id
            task_id = data.get("taskId") or task_id
            message_id = data.get("messageId") or message_id
        elif ev_name == "progress":
            progress_events.append(
                {
                    "stage": data.get("stage"),
                    "elapsed_ms": round((time.perf_counter() - t_start) * 1000.0, 2),
                }
            )
        elif ev_name == "message":
            if data.get("type") == "response":
                delta = data.get("delta") or ""
                if delta:
                    if client_ttft_ms is None:
                        client_ttft_ms = round((time.perf_counter() - t_start) * 1000.0, 2)
                    answer_parts.append(delta)
        elif ev_name == "snapshot":
            content = data.get("content")
            if isinstance(content, str):
                answer_parts.clear()
                answer_parts.append(content)
                if content and client_ttft_ms is None:
                    client_ttft_ms = round((time.perf_counter() - t_start) * 1000.0, 2)
        elif ev_name == "sources":
            if isinstance(data.get("sources"), list):
                sources = data["sources"]
        elif ev_name == "finish":
            terminal_event = "finish"
            conversation_id = data.get("conversationId") or conversation_id
            task_id = data.get("taskId") or task_id
            message_id = data.get("messageId") or message_id
            status = str(data.get("status") or "SUCCESS")
        elif ev_name == "cancel":
            terminal_event = "cancel"
            conversation_id = data.get("conversationId") or conversation_id
            task_id = data.get("taskId") or task_id
            message_id = data.get("messageId") or message_id
            status = "CANCELLED"
            failure_category = "cancelled"
        elif ev_name == "error":
            terminal_event = "error"
            status = "FAILED"
            error_message = str(data.get("error") or data)
            failure_category = "sse_error"
        elif ev_name == "replaced":
            terminal_event = "replaced"
            status = "FAILED"
            error_message = "SSE stream replaced"
            failure_category = "sse_replaced"

    read_timeout = max(30.0, min(request_timeout, 320.0))
    try:
        with session.post(
            f"{BASE_URL}/rag/v3/chat",
            json=req_body,
            headers=headers,
            stream=True,
            timeout=(15.0, read_timeout),
        ) as resp:
            http_status = resp.status_code
            if http_status != 200:
                body_text = resp.text[:1000]
                status = "FAILED"
                error_message = f"HTTP {http_status}: {body_text}"
                failure_category = "rate_limited" if http_status == 429 else "http_error"
            else:
                event_name = "message"
                data_lines: List[str] = []
                for raw_line in resp.iter_lines(decode_unicode=False):
                    if time.perf_counter() > wall_deadline:
                        raise TimeoutError(f"Client wall timeout exceeded ({request_timeout}s)")
                    if raw_line is None:
                        continue
                    line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                    if line == "":
                        handle_event(event_name, data_lines)
                        event_name = "message"
                    elif line.startswith(":"):
                        continue
                    elif line.startswith("event:"):
                        event_name = line[len("event:") :].strip()
                    elif line.startswith("data:"):
                        val = line[len("data:") :]
                        if val.startswith(" "):
                            val = val[1:]
                        data_lines.append(val)
                handle_event(event_name, data_lines)

                if terminal_event is None:
                    status = "FAILED"
                    failure_category = "stream_incomplete"
                    error_message = "SSE stream closed without terminal event"
                elif sse_parse_errors and status == "SUCCESS":
                    error_message = "; ".join(sse_parse_errors)
    except (requests.exceptions.Timeout, TimeoutError) as exc:
        status = "FAILED"
        failure_category = "timeout"
        error_message = str(exc)
    except requests.exceptions.RequestException as exc:
        status = "FAILED"
        failure_category = "connection_error"
        error_message = str(exc)

    client_latency_ms = round((time.perf_counter() - t_start) * 1000.0, 2)
    answer_text = "".join(answer_parts)

    task_row = query_task_row(task_id) if status != "SUCCESS" and task_id else None
    if status != "SUCCESS":
        failure_category = classify_failure(http_status, error_message, task_row, failure_category or "unknown_error")

    if task_id:
        trace_info = fetch_trace_by_task_id(session, token, task_id, status, trace_timeout)
    else:
        trace_info = {
            "trace_id": None,
            "trace_status": "MISSING_TASK_ID",
            "trace_complete": False,
            "trace_wait_ms": 0.0,
            "trace_missing_reason": "no_task_id_received",
            "run": None,
            "nodes": [],
        }

    session.close()

    finished_at = now_iso()
    run_obj = trace_info.get("run") or {}
    server_ttft_ms = run_obj.get("ttftMs")
    server_duration_ms = run_obj.get("durationMs")

    ret_node = next((n for n in reversed(trace_info["nodes"]) if n.get("nodeType") == "RETRIEVAL"), None)
    ret_extra = (ret_node or {}).get("extra") or {}
    evidence_status = ret_extra.get("evidenceStatus")
    follow_up_queries = ret_extra.get("followUp") or []

    pred_record = {
        "qid": qid,
        "source": item["source"],
        "source_qid": item["source_qid"],
        "question_type": item["question_type"],
        "answerable": bool(item["answerable"]),
        "missing_subject": item.get("missing_subject"),
        "gold_pids": item.get("pids") or [],
        "question": item["question"],
        "request_id": request_id,
        "conversation_id": conversation_id,
        "task_id": task_id,
        "message_id": message_id,
        "trace_id": trace_info["trace_id"],
        "http_status": http_status,
        "status": status,
        "terminal_event": terminal_event,
        "failure_category": failure_category,
        "error_message": error_message,
        "task_db": task_row,
        "answer": answer_text,
        "sources": sources,
        "client_ttft_ms": client_ttft_ms,
        "client_latency_ms": client_latency_ms,
        "server_ttft_ms": server_ttft_ms,
        "server_duration_ms": server_duration_ms,
        "progress_events": progress_events,
        "evidence_status": evidence_status,
        "follow_up_queries": follow_up_queries,
        "trace_status": trace_info["trace_status"],
        "trace_complete": trace_info["trace_complete"],
        "trace_wait_ms": trace_info["trace_wait_ms"],
        "trace_missing_reason": trace_info["trace_missing_reason"],
        "started_at": started_at,
        "finished_at": finished_at,
    }

    trace_record = {
        "qid": qid,
        "task_id": task_id,
        "trace_id": trace_info["trace_id"],
        "conversation_id": conversation_id,
        "trace_status": trace_info["trace_status"],
        "trace_complete": trace_info["trace_complete"],
        "trace_wait_ms": trace_info["trace_wait_ms"],
        "trace_missing_reason": trace_info["trace_missing_reason"],
        "run": trace_info["run"],
        "nodes": trace_info["nodes"],
    }

    failures: List[Dict[str, Any]] = []
    if status != "SUCCESS" or http_status != 200:
        failures.append(
            {
                "qid": qid,
                "task_id": task_id,
                "trace_id": trace_info["trace_id"],
                "stage": "request",
                "failure_type": failure_category or "request_failed",
                "severity": "error",
                "http_status": http_status,
                "error_message": error_message or f"status={status}",
                "timestamp": finished_at,
            }
        )
    if not trace_info["trace_complete"]:
        failures.append(
            {
                "qid": qid,
                "task_id": task_id,
                "trace_id": trace_info["trace_id"],
                "stage": "trace",
                "failure_type": "trace_incomplete",
                "severity": "error",
                "http_status": http_status,
                "error_message": trace_info["trace_missing_reason"] or "trace incomplete",
                "timestamp": finished_at,
            }
        )
    if sse_parse_errors:
        failures.append(
            {
                "qid": qid,
                "task_id": task_id,
                "trace_id": trace_info["trace_id"],
                "stage": "sse",
                "failure_type": "sse_parse_error",
                "severity": "warning",
                "http_status": http_status,
                "error_message": "; ".join(sse_parse_errors),
                "timestamp": finished_at,
            }
        )
    if status == "SUCCESS" and evidence_status == "UNCHECKED":
        failures.append(
            {
                "qid": qid,
                "task_id": task_id,
                "trace_id": trace_info["trace_id"],
                "stage": "retrieval_jev",
                "failure_type": "jev_sufficiency_unchecked",
                "severity": "warning",
                "http_status": http_status,
                "error_message": "evidenceStatus=UNCHECKED while rag.jev.enabled=true",
                "timestamp": finished_at,
            }
        )

    return pred_record, trace_record, failures


def load_chunk_lengths(kb_id: str) -> Dict[str, int]:
    raw = sql(
        f"""
        SET paradedb.planner_warnings=off;
        SELECT id, length(content)
        FROM t_knowledge_chunk
        WHERE kb_id='{kb_id}' AND deleted=0 AND published AND enabled=1 AND chunk_type='text';
        """
    )
    lengths: Dict[str, int] = {}
    for line in raw.splitlines():
        if "|" in line:
            cid, ln = line.split("|", 1)
            lengths[cid.strip()] = int(ln.strip())
    return lengths


def estimate_jev_usage(trace_rec: Dict[str, Any], chunk_lens: Dict[str, int]) -> Tuple[int, int]:
    nodes = trace_rec.get("nodes") or []
    ret_node = next((n for n in reversed(nodes) if n.get("nodeType") == "RETRIEVAL"), None)
    if not ret_node:
        return 0, 0
    stages = ((ret_node.get("extra") or {}).get("stages")) or {}
    fused = (stages.get("fused") or [])[:40]
    selected = (stages.get("selected") or [])[:10]
    fu_fused = (stages.get("followUp/fused") or [])[:24]

    c1_chars = sum(min(chunk_lens.get(str(c.get("chunkId") or ""), 2000), 7500) for c in fused)
    sel_chars = sum(min(chunk_lens.get(str(c.get("chunkId") or ""), 1800), 1800) for c in selected)
    c2_chars = sum(min(chunk_lens.get(str(c.get("chunkId") or ""), 2000), 7500) for c in fu_fused)
    n_cands = len(fused) + len(fu_fused)
    est_calls = (math.ceil(len(fused) / 20) if fused else 0) + 1
    if fu_fused:
        est_calls += math.ceil(len(fu_fused) / 20) + 1
    est_tokens = int((c1_chars + sel_chars + c2_chars) / 2.5) + n_cands * 300 + 600
    return est_tokens, est_calls


def check_jev_429_in_log(before: Dict[str, Any], after: Dict[str, Any]) -> bool:
    if (
        not before.get("exists")
        or not after.get("exists")
        or before.get("inode") != after.get("inode")
        or after.get("size", 0) <= before.get("size", 0)
    ):
        return False
    start = int(before["size"])
    end = int(after["size"])
    with LOG_PATH.open("rb") as f:
        f.seek(start)
        chunk = f.read(end - start).decode("utf-8", errors="replace")
    return (
        "JEV 请求失败: HTTP 429" in chunk
        or "JEV 上下文判别未完成" in chunk
        or "JEV EVIDENCE_SUFFICIENCY unavailable" in chunk
    )


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run DocuMind DM200 formal baseline evaluation.")
    parser.add_argument(
        "--out",
        default=str(HERE / "results/dm200/run_001"),
        help="Output run directory (default: evaluation/results/dm200/run_001)",
    )
    parser.add_argument("--concurrency", type=int, default=1, help="Concurrent request workers (default: 1)")
    parser.add_argument("--cooldown", type=float, default=2.0, help="Min seconds between questions at concurrency=1")
    parser.add_argument(
        "--jev-tpm-budget",
        type=int,
        default=90000,
        help="Rolling 62s estimated JEV token budget at concurrency=1 (default: 90000)",
    )
    parser.add_argument(
        "--jev-rpm-budget",
        type=int,
        default=10,
        help="Rolling 62s estimated JEV API call budget at concurrency=1 (default: 10)",
    )
    parser.add_argument(
        "--jev-429-cooldown",
        type=float,
        default=62.0,
        help="Cooldown seconds when JEV 429/UNCHECKED is detected at concurrency=1 (default: 62.0)",
    )
    parser.add_argument("--limit", type=int, default=None, help="Run at most N pending questions in this invocation")
    parser.add_argument("--qids", default=None, help="Comma-separated list of specific qids to consider")
    parser.add_argument(
        "--retry-failed",
        action="store_true",
        help="Re-run qids whose latest prediction failed or had incomplete trace",
    )
    parser.add_argument("--request-timeout", type=float, default=330.0, help="Per-question wall timeout in seconds")
    parser.add_argument("--trace-timeout", type=float, default=15.0, help="Trace flush poll timeout in seconds")
    parser.add_argument("--mode", choices=("QUICK", "AGENT"), default="QUICK", help="Chat mode (default: QUICK)")
    return parser.parse_args()


def main() -> None:
    global RUN_MODE
    args = parse_args()
    RUN_MODE = args.mode
    require(args.concurrency >= 1, "--concurrency must be >= 1")
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    lock_file = (out_dir / "run.lock").open("a+", encoding="utf-8")
    try:
        fcntl.flock(lock_file, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise SystemExit(f"Another run_dm200.py process is holding {out_dir / 'run.lock'}") from None

    inv_started_at = now_iso()
    start_log = log_snapshot()

    kb_id, token, kb_stats, redacted_settings = verify_runtime_environment()
    dataset_rows, dataset_meta = load_dataset()
    git = git_info()

    config_path = out_dir / "config.json"
    existing_config = json.loads(config_path.read_text(encoding="utf-8")) if config_path.exists() else {}
    log_windows = list(existing_config.get("log_windows") or [])

    config_payload = {
        "run_id": out_dir.name,
        "started_at": existing_config.get("started_at") or inv_started_at,
        "updated_at": inv_started_at,
        "git": git,
        "dataset": dataset_meta,
        "knowledge_base": {
            "id": kb_id,
            "name": "DM200",
            "collection_name": COLLECTION,
            "doc_count": kb_stats["doc_count"],
            "chunk_count": kb_stats["chunk_count"],
            "vector_count": kb_stats["vector_count"],
            "fallback_policy": kb_stats["fallback_policy"],
        },
        "execution": {
            "endpoint": f"{BASE_URL}/rag/v3/chat",
            "mode": args.mode,
            "concurrency": args.concurrency,
            "cooldown_s": args.cooldown if args.concurrency == 1 else None,
            "jev_tpm_budget": args.jev_tpm_budget if args.concurrency == 1 else None,
            "jev_rpm_budget": args.jev_rpm_budget if args.concurrency == 1 else None,
            "jev_429_cooldown_s": args.jev_429_cooldown if args.concurrency == 1 else None,
            "max_output_tokens": redacted_settings.get("rag.chat.maxOutputTokens"),
            "independent_conversation_per_question": True,
            "follow_up_enabled": True,
            "jev_enabled": True,
            "hybrid_retrieval_enabled": True,
            "grounding_mode": "STRICT",
            "retrieval_diagnostics_enabled": True,
            "feedback_write_enabled": False,
            "request_timeout_s": args.request_timeout,
            "trace_timeout_s": args.trace_timeout,
        },
        "models": {
            "embedding": MODEL,
            "reranker": "BAAI/bge-reranker-v2-m3",
            "jev": redacted_settings.get("rag.jev.model"),
            "jev_protocol": redacted_settings.get("rag.jev.protocol"),
            "chat": redacted_settings.get("ai.chat.deepseek-v4.1-flash.model"),
            "judge": None,
        },
        "active_settings": redacted_settings,
        "log_windows": log_windows,
    }
    atomic_write_json(config_path, config_payload)

    pred_path = out_dir / "predictions.jsonl"
    trace_path = out_dir / "traces.jsonl"
    fail_path = out_dir / "failures.jsonl"

    existing_preds = read_latest_jsonl_by_qid(pred_path)
    existing_traces = read_latest_jsonl_by_qid(trace_path)

    selected_qids: Optional[set[int]] = None
    if args.qids:
        selected_qids = {int(x.strip()) for x in args.qids.split(",") if x.strip()}

    pending: List[Dict[str, Any]] = []
    for row in dataset_rows:
        qid = int(row["qid"])
        if selected_qids is not None and qid not in selected_qids:
            continue
        prev_pred = existing_preds.get(qid)
        prev_trace = existing_traces.get(qid)
        if prev_pred is not None and prev_trace is not None:
            if not args.retry_failed:
                continue
            if prev_pred.get("status") == "SUCCESS" and prev_trace.get("trace_complete") is True:
                continue
        pending.append(row)

    if args.limit is not None:
        pending = pending[: max(0, args.limit)]

    print(
        f"DM200 runner ready: kb={kb_id}, total={len(dataset_rows)}, "
        f"already_done={len(existing_preds)}, to_run={len(pending)}, concurrency={args.concurrency}",
        flush=True,
    )

    write_lock = threading.Lock()
    completed_count = 0
    error_count = 0
    chunk_lens = load_chunk_lengths(kb_id) if args.concurrency == 1 else {}

    def record_result(
        item: Dict[str, Any],
        pred_rec: Dict[str, Any],
        trace_rec: Dict[str, Any],
        fail_recs: List[Dict[str, Any]],
        extra_note: str = "",
    ) -> None:
        nonlocal completed_count, error_count
        qid = int(item["qid"])
        append_jsonl_locked(write_lock, pred_path, pred_rec)
        append_jsonl_locked(write_lock, trace_path, trace_rec)
        for fr in fail_recs:
            append_jsonl_locked(write_lock, fail_path, fr)
        completed_count += 1
        if pred_rec["status"] != "SUCCESS" or not trace_rec["trace_complete"]:
            error_count += 1
        fu = pred_rec.get("follow_up_queries") or []
        print(
            f"[{completed_count}/{len(pending)}] qid={qid} ({item['source']}/{item['question_type']}) "
            f"status={pred_rec['status']} ttft={pred_rec.get('client_ttft_ms')}ms "
            f"lat={pred_rec.get('client_latency_ms')}ms ev={pred_rec.get('evidence_status')} "
            f"followUp={len(fu)} trace={trace_rec['trace_complete']}{extra_note}",
            flush=True,
        )

    try:
        if pending and args.concurrency == 1:
            jev_window: Deque[Tuple[float, int, int]] = deque()
            last_finished_mono: Optional[float] = None
            # On resume shortly after a prior run, ensure SiliconFlow JEV window is clean.
            if existing_preds:
                recent_ts = [
                    datetime.fromisoformat(p["finished_at"]).timestamp()
                    for p in existing_preds.values()
                    if p.get("finished_at")
                ]
                if recent_ts:
                    since_last = time.time() - max(recent_ts)
                    if 0 <= since_last < 62.0:
                        wait_resume = 62.0 - since_last
                        print(f"[pacer] resume cooldown {wait_resume:.1f}s for fresh JEV window", flush=True)
                        time.sleep(wait_resume)

            for idx, item in enumerate(pending):
                if idx > 0:
                    if last_finished_mono is not None:
                        since_done = time.monotonic() - last_finished_mono
                        if since_done < args.cooldown:
                            time.sleep(args.cooldown - since_done)
                    while True:
                        now_m = time.monotonic()
                        while jev_window and now_m - jev_window[0][0] >= 62.0:
                            jev_window.popleft()
                        if not jev_window:
                            break
                        tot_tok = sum(t for _, t, _ in jev_window)
                        tot_calls = sum(c for _, _, c in jev_window)
                        if tot_tok < args.jev_tpm_budget and tot_calls < args.jev_rpm_budget:
                            break
                        wait_s = max(0.2, 62.0 - (now_m - jev_window[0][0]) + 0.15)
                        print(
                            f"[pacer] waiting {wait_s:.1f}s for JEV budget "
                            f"(tokens={tot_tok}/{args.jev_tpm_budget}, calls={tot_calls}/{args.jev_rpm_budget})",
                            flush=True,
                        )
                        time.sleep(wait_s)

                q_log_before = log_snapshot()
                qid = int(item["qid"])
                try:
                    pred_rec, trace_rec, fail_recs = execute_one_question(
                        item,
                        kb_id,
                        token,
                        out_dir.name,
                        args.request_timeout,
                        args.trace_timeout,
                    )
                except Exception as exc:
                    ts = now_iso()
                    pred_rec = {
                        "qid": qid,
                        "source": item["source"],
                        "source_qid": item["source_qid"],
                        "question_type": item["question_type"],
                        "answerable": bool(item["answerable"]),
                        "gold_pids": item.get("pids") or [],
                        "question": item["question"],
                        "status": "FAILED",
                        "failure_category": "runner_exception",
                        "error_message": str(exc),
                        "answer": "",
                        "sources": [],
                        "trace_complete": False,
                        "finished_at": ts,
                    }
                    trace_rec = {
                        "qid": qid,
                        "task_id": None,
                        "trace_id": None,
                        "trace_status": "RUNNER_EXCEPTION",
                        "trace_complete": False,
                        "trace_missing_reason": str(exc),
                        "run": None,
                        "nodes": [],
                    }
                    fail_recs = [
                        {
                            "qid": qid,
                            "task_id": None,
                            "trace_id": None,
                            "stage": "runner",
                            "failure_type": "runner_exception",
                            "severity": "error",
                            "http_status": None,
                            "error_message": str(exc),
                            "timestamp": ts,
                        }
                    ]
                q_log_after = log_snapshot()
                est_tokens, est_calls = estimate_jev_usage(trace_rec, chunk_lens)
                record_result(
                    item,
                    pred_rec,
                    trace_rec,
                    fail_recs,
                    extra_note=f" jev~{est_tokens}t/{est_calls}c",
                )
                hit_429 = (pred_rec.get("evidence_status") == "UNCHECKED") or check_jev_429_in_log(
                    q_log_before, q_log_after
                )
                if hit_429:
                    print(
                        f"[pacer] detected JEV 429/UNCHECKED on qid={qid}; resetting window",
                        flush=True,
                    )
                    jev_window.clear()
                    if idx < len(pending) - 1:
                        print(f"[pacer] sleeping {args.jev_429_cooldown:.1f}s cooldown", flush=True)
                        time.sleep(args.jev_429_cooldown)
                else:
                    jev_window.append((time.monotonic(), est_tokens, est_calls))
                last_finished_mono = time.monotonic()

        elif pending:
            with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
                futures = {
                    pool.submit(
                        execute_one_question,
                        item,
                        kb_id,
                        token,
                        out_dir.name,
                        args.request_timeout,
                        args.trace_timeout,
                    ): item
                    for item in pending
                }
                for future in as_completed(futures):
                    item = futures[future]
                    qid = int(item["qid"])
                    try:
                        pred_rec, trace_rec, fail_recs = future.result()
                    except Exception as exc:
                        ts = now_iso()
                        pred_rec = {
                            "qid": qid,
                            "source": item["source"],
                            "source_qid": item["source_qid"],
                            "question_type": item["question_type"],
                            "answerable": bool(item["answerable"]),
                            "gold_pids": item.get("pids") or [],
                            "question": item["question"],
                            "status": "FAILED",
                            "failure_category": "runner_exception",
                            "error_message": str(exc),
                            "answer": "",
                            "sources": [],
                            "trace_complete": False,
                            "finished_at": ts,
                        }
                        trace_rec = {
                            "qid": qid,
                            "task_id": None,
                            "trace_id": None,
                            "trace_status": "RUNNER_EXCEPTION",
                            "trace_complete": False,
                            "trace_missing_reason": str(exc),
                            "run": None,
                            "nodes": [],
                        }
                        fail_recs = [
                            {
                                "qid": qid,
                                "task_id": None,
                                "trace_id": None,
                                "stage": "runner",
                                "failure_type": "runner_exception",
                                "severity": "error",
                                "http_status": None,
                                "error_message": str(exc),
                                "timestamp": ts,
                            }
                        ]
                    record_result(item, pred_rec, trace_rec, fail_recs)
    finally:
        end_log = log_snapshot()
        log_windows.append(
            {
                "invocation_started_at": inv_started_at,
                "invocation_ended_at": now_iso(),
                "questions_requested": len(pending),
                "questions_completed": completed_count,
                "log_path": str(LOG_PATH),
                "start_byte": start_log["size"],
                "end_byte": end_log["size"],
                "start_inode": start_log["inode"],
                "end_inode": end_log["inode"],
            }
        )
        config_payload["updated_at"] = now_iso()
        config_payload["log_windows"] = log_windows
        atomic_write_json(config_path, config_payload)
        fcntl.flock(lock_file, fcntl.LOCK_UN)
        lock_file.close()

    print(
        f"Invocation finished: {completed_count}/{len(pending)} completed, errors/incomplete={error_count}",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
