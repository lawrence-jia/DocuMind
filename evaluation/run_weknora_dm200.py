#!/usr/bin/env python3
"""Formal DM200 evaluation runner against live local WeKnora (quick-answer / smart-reasoning)."""
from __future__ import annotations

import argparse
import fcntl
import json
import os
import subprocess
import sys
import threading
import time
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import requests

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import DATA, DIM, LOCK, MODEL, corpus, require  # noqa: E402
from prepare_weknora_dm200 import (  # noqa: E402
    DEFAULT_KB_NAME,
    inspect_weknora_kb_db,
    load_weknora_credentials,
    resolve_synced_models,
    weknora_login,
    wk_sql,
)
from run_dm200 import (  # noqa: E402
    SENSITIVE_KEY_RE,
    append_jsonl_locked,
    atomic_write_json,
    git_info,
    load_dataset,
    now_iso,
    read_latest_jsonl_by_qid,
)

MODE_TO_AGENT = {
    "quick-answer": {"agent_id": "builtin-quick-answer", "agent_enabled": False, "endpoint": "knowledge-chat"},
    "smart-reasoning": {"agent_id": "builtin-smart-reasoning", "agent_enabled": True, "endpoint": "agent-chat"},
}


def redact_dict(obj: Any) -> Any:
    if isinstance(obj, dict):
        out: Dict[str, Any] = {}
        for k, v in obj.items():
            if SENSITIVE_KEY_RE.search(str(k)):
                out[k] = "<REDACTED>" if v else ""
            else:
                out[k] = redact_dict(v)
        return out
    if isinstance(obj, list):
        return [redact_dict(x) for x in obj]
    return obj


def docker_container_info() -> Dict[str, Any]:
    p = subprocess.run(
        ["docker", "inspect", "WeKnora-app", "--format", "{{.Image}}|{{.Config.Image}}"],
        text=True,
        capture_output=True,
    )
    if p.returncode != 0:
        return {}
    parts = p.stdout.strip().split("|", 1)
    return {
        "image_id": parts[0] if parts else None,
        "image_tag": parts[1] if len(parts) > 1 else None,
    }


def verify_weknora_environment(mode: str, kb_name: str) -> Tuple[str, str, Dict[str, Any], Dict[str, Any], Dict[str, Any], Dict[str, Any]]:
    corpus()
    base_url, email, password = load_weknora_credentials()
    token = weknora_login(base_url, email, password)
    sess = requests.Session()
    sess.headers["Authorization"] = f"Bearer {token}"

    models = resolve_synced_models(sess, base_url)
    kbs_resp = sess.get(f"{base_url}/knowledge-bases", timeout=30)
    kbs_resp.raise_for_status()
    kb = next((x for x in (kbs_resp.json().get("data") or []) if x.get("name") == kb_name), None)
    require(kb is not None, f"WeKnora KB '{kb_name}' not found")
    kb_id = str(kb["id"])
    require(
        kb.get("embedding_model_id") == models["embedding"]["id"],
        f"KB '{kb_name}' embedding_model_id={kb.get('embedding_model_id')} != synced {models['embedding']['id']}",
    )

    kb_stats = inspect_weknora_kb_db(kb_id)
    require(
        kb_stats["completed_docs"] == LOCK["parts"]
        and kb_stats["failed_docs"] == 0
        and kb_stats["chunk_count"] > 0
        and kb_stats["embedding_count"] == kb_stats["chunk_count"]
        and kb_stats["embedding_dims"] == [DIM],
        f"Unexpected WeKnora DM200 DB state: {kb_stats}",
    )

    agents_resp = sess.get(f"{base_url}/agents", timeout=30)
    agents_resp.raise_for_status()
    target_agent_id = MODE_TO_AGENT[mode]["agent_id"]
    agent = next((a for a in (agents_resp.json().get("data") or []) if a.get("id") == target_agent_id), None)
    require(agent is not None, f"Agent {target_agent_id} not found in WeKnora")
    acfg = agent.get("config") or {}
    require(
        acfg.get("model_id") == models["chat"]["id"] and acfg.get("rerank_model_id") == models["rerank"]["id"],
        f"Agent {target_agent_id} model mismatch: model_id={acfg.get('model_id')}, rerank_model_id={acfg.get('rerank_model_id')}",
    )

    return base_url, token, kb, kb_stats, redact_dict(models), redact_dict(agent)


def fetch_db_session_messages(session_id: str) -> List[Dict[str, Any]]:
    raw = wk_sql(
        f"""
        SELECT coalesce(json_agg(row_to_json(m) ORDER BY m.created_at), '[]'::json)
        FROM (
            SELECT id, role, content, knowledge_references, agent_steps, model_id, run_state, rendered_content, created_at
            FROM messages
            WHERE session_id = '{session_id}' AND deleted_at IS NULL
        ) m;
        """
    )
    if not raw:
        return []
    return json.loads(raw)


def execute_one_question(
    item: Dict[str, Any],
    mode: str,
    base_url: str,
    token: str,
    kb_id: str,
    chat_model_id: str,
    request_timeout: float,
) -> Tuple[Dict[str, Any], Dict[str, Any], List[Dict[str, Any]]]:
    qid = int(item["qid"])
    mode_cfg = MODE_TO_AGENT[mode]
    started_at = now_iso()
    t_start = time.perf_counter()
    wall_deadline = t_start + request_timeout

    sess = requests.Session()
    headers = {
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
        "Connection": "close",
    }

    session_id: Optional[str] = None
    http_status: Optional[int] = None
    status = "FAILED"
    failure_category: Optional[str] = None
    error_message: Optional[str] = None
    client_ttft_ms: Optional[float] = None
    answer_chunks: List[str] = []
    thinking_chunks: List[str] = []
    sse_references: List[Dict[str, Any]] = []
    tool_calls: List[Dict[str, Any]] = []
    tool_results: List[Dict[str, Any]] = []
    raw_events: List[Dict[str, Any]] = []
    sse_parse_errors: List[str] = []
    complete_seen = False
    suspended_reason: Optional[str] = None
    web_search_invoked = False

    try:
        # 1. Create fresh session per question
        title = f"dm200-q{qid:03d}"
        s_resp = sess.post(
            f"{base_url}/sessions",
            headers=headers,
            json={"title": title, "description": f"DM200 {mode} qid={qid}"},
            timeout=30,
        )
        s_resp.raise_for_status()
        session_id = (s_resp.json().get("data") or {}).get("id")
        if not session_id:
            raise RuntimeError(f"Create session returned no id: {s_resp.text[:300]}")

        req_body = {
            "query": item["question"],
            "knowledge_base_ids": [kb_id],
            "agent_enabled": mode_cfg["agent_enabled"],
            "agent_id": mode_cfg["agent_id"],
            "summary_model_id": chat_model_id,
            "web_search_enabled": False,
            "disable_title": True,
        }
        chat_url = f"{base_url}/{mode_cfg['endpoint']}/{session_id}"
        stream_headers = dict(headers)
        stream_headers["Accept"] = "text/event-stream"

        read_timeout = max(30.0, min(request_timeout, 360.0))
        with sess.post(
            chat_url,
            headers=stream_headers,
            json=req_body,
            stream=True,
            timeout=(15.0, read_timeout),
        ) as resp:
            http_status = resp.status_code
            if http_status != 200:
                status = "FAILED"
                error_message = f"HTTP {http_status}: {resp.text[:1000]}"
                failure_category = "rate_limited" if http_status == 429 else "http_error"
            else:
                for raw_line in resp.iter_lines(decode_unicode=False):
                    if time.perf_counter() > wall_deadline:
                        raise TimeoutError(f"Client wall timeout exceeded ({request_timeout}s)")
                    if not raw_line:
                        continue
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    raw_data = line[len("data:") :].strip()
                    if not raw_data or raw_data == "[DONE]":
                        continue
                    try:
                        evt = json.loads(raw_data)
                    except json.JSONDecodeError as exc:
                        sse_parse_errors.append(f"json_err={exc}: {raw_data[:160]}")
                        continue

                    elapsed_ms = round((time.perf_counter() - t_start) * 1000.0, 2)
                    rtype = evt.get("response_type")
                    if rtype == "answer":
                        content = evt.get("content") or ""
                        if content:
                            if client_ttft_ms is None:
                                client_ttft_ms = elapsed_ms
                            answer_chunks.append(str(content))
                    elif rtype == "thinking":
                        tcontent = evt.get("content") or ""
                        if tcontent:
                            thinking_chunks.append(str(tcontent))
                    elif rtype == "references":
                        refs = evt.get("knowledge_references") or (evt.get("data") or {}).get("references") or []
                        if isinstance(refs, list):
                            sse_references = refs
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms, "ref_count": len(refs) if isinstance(refs, list) else 0})
                    elif rtype == "tool_call":
                        data = evt.get("data") or {}
                        tname = str(data.get("tool_name") or data.get("name") or evt.get("tool_name") or "")
                        if "web_search" in tname.lower() or "web_fetch" in tname.lower():
                            web_search_invoked = True
                        tool_calls.append({"elapsed_ms": elapsed_ms, "tool_name": tname, "data": data, "content": evt.get("content")})
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms, "tool_name": tname})
                    elif rtype == "tool_result":
                        data = evt.get("data") or {}
                        tool_results.append({"elapsed_ms": elapsed_ms, "data": data, "content": evt.get("content")})
                        raw_events.append({
                            "response_type": rtype,
                            "elapsed_ms": elapsed_ms,
                            "display_type": data.get("display_type") if isinstance(data, dict) else None,
                            "count": data.get("count") if isinstance(data, dict) else None,
                        })
                    elif rtype in ("agent_prompt_required", "run_suspended", "tool_approval_required"):
                        suspended_reason = f"{rtype}: {str(evt.get('data') or evt.get('content') or '')[:200]}"
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms, "event": evt})
                    elif rtype == "error":
                        error_message = str(evt.get("content") or evt.get("error") or evt)
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms, "error": error_message})
                    elif rtype == "complete":
                        complete_seen = True
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms, "done": evt.get("done")})
                    else:
                        raw_events.append({"response_type": rtype, "elapsed_ms": elapsed_ms})

                answer_text_tmp = "".join(answer_chunks).strip()
                if error_message:
                    status = "FAILED"
                    msg_l = error_message.lower()
                    if "429" in msg_l or "rate" in msg_l:
                        failure_category = "rate_limited"
                    elif "timeout" in msg_l or "timed out" in msg_l:
                        failure_category = "timeout"
                    else:
                        failure_category = "model_or_retrieval_error"
                elif suspended_reason:
                    status = "FAILED"
                    failure_category = "agent_suspended"
                    error_message = suspended_reason
                elif not complete_seen and not answer_text_tmp:
                    status = "FAILED"
                    failure_category = "stream_incomplete"
                    error_message = "SSE stream ended without complete or answer"
                elif not answer_text_tmp:
                    status = "FAILED"
                    failure_category = "empty_answer"
                    error_message = "Empty answer returned"
                else:
                    status = "SUCCESS"
    except (requests.exceptions.Timeout, TimeoutError) as exc:
        status = "FAILED"
        failure_category = "timeout"
        error_message = str(exc)
    except Exception as exc:
        status = "FAILED"
        failure_category = "connection_error"
        error_message = str(exc)
    finally:
        sess.close()

    client_latency_ms = round((time.perf_counter() - t_start) * 1000.0, 2)
    answer_text = "".join(answer_chunks).strip()

    # Fetch persisted DB assistant message (brief wait so async DB save finishes cleanly)
    db_assistant_msg: Optional[Dict[str, Any]] = None
    if session_id:
        for _ in range(6):
            try:
                msgs = fetch_db_session_messages(session_id)
                asst = [m for m in msgs if m.get("role") == "assistant"]
                if asst:
                    db_assistant_msg = asst[-1]
                    if db_assistant_msg.get("content") or db_assistant_msg.get("knowledge_references") or db_assistant_msg.get("agent_steps"):
                        break
            except Exception:
                pass
            time.sleep(0.25)

    # Prefer non-empty DB knowledge_references if SSE didn't carry them, else SSE
    db_refs = (db_assistant_msg or {}).get("knowledge_references") or []
    final_refs = sse_references if sse_references else (db_refs if isinstance(db_refs, list) else [])
    agent_steps = (db_assistant_msg or {}).get("agent_steps") or []

    finished_at = now_iso()

    pred_record = {
        "qid": qid,
        "source": item["source"],
        "source_qid": item["source_qid"],
        "question_type": item["question_type"],
        "answerable": bool(item["answerable"]),
        "missing_subject": item.get("missing_subject"),
        "gold_pids": item.get("pids") or [],
        "question": item["question"],
        "session_id": session_id,
        "message_id": (db_assistant_msg or {}).get("id"),
        "mode": mode,
        "agent_id": mode_cfg["agent_id"],
        "http_status": http_status,
        "status": status,
        "complete_seen": complete_seen,
        "failure_category": failure_category,
        "error_message": error_message,
        "web_search_invoked": web_search_invoked,
        "answer": answer_text,
        "sources": final_refs,
        "client_ttft_ms": client_ttft_ms,
        "client_latency_ms": client_latency_ms,
        "trace_complete": bool(db_assistant_msg is not None or final_refs or tool_results or status != "SUCCESS"),
        "started_at": started_at,
        "finished_at": finished_at,
    }

    trace_record = {
        "qid": qid,
        "session_id": session_id,
        "message_id": (db_assistant_msg or {}).get("id"),
        "mode": mode,
        "status": status,
        "complete_seen": complete_seen,
        "web_search_invoked": web_search_invoked,
        "sse_references": sse_references,
        "db_knowledge_references": db_refs,
        "tool_calls": tool_calls,
        "tool_results": tool_results,
        "agent_steps": agent_steps,
        "thinking_length": len("".join(thinking_chunks)),
        "run_state": (db_assistant_msg or {}).get("run_state"),
        "raw_events": raw_events,
    }

    failures: List[Dict[str, Any]] = []
    if status != "SUCCESS" or http_status != 200:
        failures.append(
            {
                "qid": qid,
                "session_id": session_id,
                "stage": "request",
                "failure_type": failure_category or "request_failed",
                "severity": "error",
                "http_status": http_status,
                "error_message": error_message or f"status={status}",
                "timestamp": finished_at,
            }
        )
    if web_search_invoked:
        failures.append(
            {
                "qid": qid,
                "session_id": session_id,
                "stage": "tool",
                "failure_type": "web_search_leakage",
                "severity": "error",
                "http_status": http_status,
                "error_message": "web_search or web_fetch was unexpectedly invoked",
                "timestamp": finished_at,
            }
        )
    if sse_parse_errors:
        failures.append(
            {
                "qid": qid,
                "session_id": session_id,
                "stage": "sse",
                "failure_type": "sse_parse_error",
                "severity": "warning",
                "http_status": http_status,
                "error_message": "; ".join(sse_parse_errors),
                "timestamp": finished_at,
            }
        )

    return pred_record, trace_record, failures


def main() -> None:
    parser = argparse.ArgumentParser(description="Run DM200 benchmark against WeKnora.")
    parser.add_argument("--mode", required=True, choices=["quick-answer", "smart-reasoning"], help="WeKnora mode")
    parser.add_argument("--out", required=True, help="Output directory")
    parser.add_argument("--kb-name", default=DEFAULT_KB_NAME, help="WeKnora KB name (default: DM200)")
    parser.add_argument("--concurrency", type=int, default=2, help="Parallel worker count")
    parser.add_argument("--limit", type=int, default=None, help="Run only first N remaining questions")
    parser.add_argument("--timeout", type=float, default=None, help="Per-question wall timeout (sec)")
    parser.add_argument("--retry-failed", action="store_true", help="Retry questions whose latest status is not SUCCESS")
    args = parser.parse_args()

    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    lock_path = out_dir / "run.lock"
    lock_fh = lock_path.open("w")
    try:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        raise SystemExit(f"Another run is already holding {lock_path}") from None

    if args.timeout is None:
        args.timeout = 180.0 if args.mode == "quick-answer" else 300.0

    rows, ds_meta = load_dataset()
    base_url, token, kb, kb_stats, redacted_models, redacted_agent = verify_weknora_environment(args.mode, args.kb_name)
    kb_id = str(kb["id"])
    chat_model_id = str(redacted_models["chat"]["id"])

    pred_path = out_dir / "predictions.jsonl"
    trace_path = out_dir / "traces.jsonl"
    fail_path = out_dir / "failures.jsonl"
    cfg_path = out_dir / "config.json"

    existing_preds = read_latest_jsonl_by_qid(pred_path)
    done_qids = (
        {qid for qid, rec in existing_preds.items() if rec.get("status") == "SUCCESS"}
        if args.retry_failed
        else set(existing_preds.keys())
    )
    pending = [r for r in rows if int(r["qid"]) not in done_qids]
    if args.limit is not None:
        pending = pending[: args.limit]

    cfg = {
        "run_id": f"weknora_{args.mode.replace('-', '_')}",
        "target_system": "WeKnora",
        "mode": args.mode,
        "endpoint": f"{base_url}/{MODE_TO_AGENT[args.mode]['endpoint']}/{{session_id}}",
        "started_at": now_iso(),
        "updated_at": now_iso(),
        "git": git_info(),
        "container": docker_container_info(),
        "dataset": ds_meta,
        "knowledge_base": {
            "id": kb_id,
            "name": kb.get("name"),
            "chunking_config": kb.get("chunking_config"),
            "indexing_strategy": kb.get("indexing_strategy"),
            "stats": kb_stats,
        },
        "models": redacted_models,
        "agent": redacted_agent,
        "execution": {
            "concurrency": args.concurrency,
            "timeout_seconds": args.timeout,
            "web_search_enabled": False,
            "disable_title": True,
        },
    }
    atomic_write_json(cfg_path, cfg)

    print(
        f"WeKnora DM200 ({args.mode}) ready: kb={kb_id}, chunks={kb_stats['chunk_count']}, "
        f"total={len(rows)}, already_done={len(done_qids)}, to_run={len(pending)}, concurrency={args.concurrency}",
        flush=True,
    )

    write_lock = threading.Lock()
    if pending:
        completed_now = 0
        with ThreadPoolExecutor(max_workers=max(1, args.concurrency)) as ex:
            futs = {
                ex.submit(
                    execute_one_question,
                    item,
                    args.mode,
                    base_url,
                    token,
                    kb_id,
                    chat_model_id,
                    args.timeout,
                ): item
                for item in pending
            }
            for fut in as_completed(futs):
                item = futs[fut]
                pred_rec, trace_rec, fail_recs = fut.result()
                append_jsonl_locked(write_lock, pred_path, pred_rec)
                append_jsonl_locked(write_lock, trace_path, trace_rec)
                for fr in fail_recs:
                    append_jsonl_locked(write_lock, fail_path, fr)
                completed_now += 1
                print(
                    f"[{completed_now}/{len(pending)}] qid={pred_rec['qid']} ({pred_rec['source']}/{pred_rec['question_type']}) "
                    f"status={pred_rec['status']} ttft={pred_rec['client_ttft_ms']}ms lat={pred_rec['client_latency_ms']}ms "
                    f"refs={len(pred_rec['sources'])} tools={len(trace_rec['tool_calls'])}",
                    flush=True,
                )

    cfg["updated_at"] = now_iso()
    all_preds = read_latest_jsonl_by_qid(pred_path)
    cfg["completed_questions"] = len(all_preds)
    cfg["status_summary"] = dict(Counter(p.get("status") for p in all_preds.values()))
    atomic_write_json(cfg_path, cfg)
    print(f"Finished batch: total_saved={len(all_preds)}/{len(rows)}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
