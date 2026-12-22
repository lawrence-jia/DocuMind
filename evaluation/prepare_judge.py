"""Freeze the three systems' original answers and observed evidence. No scoring or live chat."""
import hashlib
import json
import re
import sqlite3
import subprocess
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
DATA = HERE / "data/dm200"
RAW = HERE / "results/dm200"
RUNS = {"documind": "run_001", "quick": "weknora_quick_answer", "smart": "weknora_smart_reasoning"}
OUT = RAW / RUNS["documind"] / "judged"


def require(value, message):
    if not value:
        raise ValueError(message)


def lines(path):
    with path.open(encoding="utf-8") as file:
        for line in file:
            if line.strip():
                yield json.loads(line)


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def write(path, text):
    temp = path.with_suffix(".tmp")
    temp.write_text(text, encoding="utf-8")
    temp.replace(path)


def recover(kb, ids):
    """One read-only query, restricted to the exact DM200 KB and recorded read_document IDs."""
    if not ids:
        return {}
    require(all(re.fullmatch(r"[0-9a-fA-F-]{36}", v) for v in [kb, *ids]), "Invalid KB/chunk ID")
    values = ",".join(f"'{v}'" for v in sorted(ids))
    sql = f"""BEGIN READ ONLY;
        SELECT json_build_array(c.id,k.file_name,c.content,c.updated_at)
        FROM chunks c JOIN knowledges k ON c.knowledge_id=k.id
        WHERE c.knowledge_base_id='{kb}' AND k.knowledge_base_id='{kb}'
        AND c.deleted_at IS NULL AND k.deleted_at IS NULL AND c.id IN ({values});
        COMMIT;"""
    data = subprocess.run(["docker", "exec", "-i", "WeKnora-postgres", "psql", "-XqAt", "-v",
                           "ON_ERROR_STOP=1", "-U", "postgres", "-d", "WeKnora"],
                          input=sql, capture_output=True, text=True, check=True).stdout
    rows = [json.loads(line) for line in data.splitlines() if line.strip()]
    require(len(rows) == len(ids), "Missing or duplicated WeKnora chunks")
    return {key: (name, body, ts) for key, name, body, ts in rows}


def tool_evidence(trace):
    chunks = {}
    for event in trace["tool_results"]:
        data = event.get("data") or {}
        if not data.get("success"):
            continue
        if data.get("display_type") == "search_results":
            for item in data["results"]:
                key = item.get("chunk_id") or item["id"]
                name = item.get("knowledge_filename") or item["knowledge_title"]
                if key not in chunks or not chunks[key][1]:
                    chunks[key] = (name, item["content"])
        if data.get("display_type") == "knowledge_chunks_list":
            for key in data.get("chunk_ids") or []:
                chunks.setdefault(key, (data["knowledge_title"], ""))
    return chunks


def freeze(raw_dir=RAW, runs=RUNS, out=OUT, *, server_timings=False):
    from datetime import datetime
    for folder in runs.values():
        for name in ("config.json", "predictions.jsonl", "traces.jsonl"):
            path = raw_dir / folder / name
            require(path.is_file(), f"Missing raw run file: {path}")
    hashes = {name: digest(DATA / name) for name in ["dm200.sqlite", "dataset.jsonl"]}
    require(hashes["dataset.jsonl"] == json.loads((HERE / "dm200.lock.json").read_text())["dataset_sha256"], "Dataset changed")
    with sqlite3.connect((DATA / "dm200.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        gold = {q: (question, answer, bool(flag), source, kind) for q, question, answer, flag, source, kind
                in db.execute("select qid,question,answer,answerable,source,question_type from questions")}
        labels = {q: sorted(pid for pid, in db.execute("select pid from qrels where qid=?", (q,))) for q in gold}
    require(len(gold) == 200 and sum(bool(v) for v in labels.values()) == 180, "Unexpected dataset")
    records, audit = [], {"hashes": hashes, "systems": {}}
    if server_timings:
        require(set(runs) == {"documind"}, "Server timings are only available for DocuMind")
        audit["timing_source"] = "server"
    for system, folder in runs.items():
        base = raw_dir / folder
        cfg = json.loads((base / "config.json").read_text())
        for name, key in [("dm200.sqlite", "dm200_sqlite_sha256"), ("dataset.jsonl", "dataset_jsonl_sha256")]:
            require(hashes[name] == cfg["dataset"][key], f"Different dataset for {system}")
        raw = list(lines(base / "predictions.jsonl"))
        ok = [p for p in raw if p["status"] == "SUCCESS"]
        by_id = {p["qid"]: p for p in ok}
        require(len(ok) == len(gold) and by_id.keys() == gold.keys(), f"Incomplete or duplicate answers in {folder}")
        audit["systems"][system] = {
            "run": folder, "attempts": len(raw), "success": len(ok),
            "failed_qids": [p["qid"] for p in raw if p["status"] != "SUCCESS"],
            "predictions_sha256": digest(base / "predictions.jsonl"),
            "traces_sha256": digest(base / "traces.jsonl"),
        }
        if system == "smart":
            calls = {}
            for trace in lines(base / "traces.jsonl"):
                qid = trace["qid"]
                if trace["session_id"] == by_id[qid]["session_id"] and trace["status"] == "SUCCESS":
                    require(qid not in calls and not trace["web_search_invoked"], f"Invalid tool trace {qid}")
                    calls[qid] = tool_evidence(trace)
            require(calls.keys() == gold.keys(), "Missing smart traces")
            lookup = {k for items in calls.values() for k, (_, text) in items.items() if not text}
            recovered = recover(cfg["knowledge_base"]["id"], lookup)
        for qid, pred in sorted(by_id.items()):
            question, reference, answerable, source, kind = gold[qid]
            require(question == pred["question"] and answerable == pred["answerable"]
                    and labels[qid] == sorted(pred["gold_pids"]) and bool(labels[qid]) == answerable,
                    f"Question or gold mismatch {system} {qid}")
            require(pred["answer"].strip() and pred["trace_complete"], f"Empty answer/trace {qid}")
            evidence = []
            if system == "smart":
                for cid, (name, text) in calls[qid].items():
                    restored = not text
                    if restored:
                        filename, text, updated = recovered[cid]
                        require(name == filename and datetime.fromisoformat(updated) <= datetime.fromisoformat(pred["started_at"]),
                                f"Chunk changed after generation {qid} {cid}")
                    evidence.append(dict(id=cid, doc=name, text=text, restored=restored))
            else:
                for item in pred["sources"]:
                    if system == "documind":
                        cid, name, text = item["chunkId"], item["docName"], item["snippet"]
                    else:
                        cid, name, text = item["id"], item.get("knowledge_filename") or item["knowledge_title"], item["content"]
                    evidence.append(dict(id=cid, doc=name, text=text, restored=False))
            require(all(re.fullmatch(r"dm200_\d{3}\.md", e["doc"]) and e["text"].strip()
                        for e in evidence), f"Unexpected evidence {system} {qid}")
            first = pred["server_ttft_ms"] if server_timings else pred["client_ttft_ms"]
            total = pred["server_duration_ms"] if server_timings else pred["client_latency_ms"]
            require(first is not None and total is not None and 0 <= first <= total, f"Invalid timing {system} {qid}")
            records.append(dict(system=system, qid=qid, question=question, reference=reference, source=source,
                                kind=kind, gold=labels[qid], answer=pred["answer"], evidence=evidence,
                                first_ms=first, total_ms=total))
    cases = out / "cases.jsonl"
    tmp = "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in records)
    require(not cases.exists() or cases.read_text() == tmp, "Existing frozen inputs differ")
    out.mkdir(exist_ok=True, parents=True)
    write(cases, tmp)
    audit["cases_sha256"] = digest(cases)
    audit["restored_questions"] = [r["qid"] for r in records if any(e["restored"] for e in r["evidence"])]
    audit["restored_slots"] = sum(e["restored"] for r in records for e in r["evidence"])
    write(out / "manifest.json", json.dumps(audit, ensure_ascii=False, indent=2) + "\n")
    print(Counter(r["system"] for r in records), "restored", len(audit["restored_questions"]), audit["restored_slots"])


def main():
    freeze()


if __name__ == "__main__":
    main()
