"""Freeze DocuMind answers and evidence from recorded runs. No scoring or live chat."""
import hashlib
import json
import re
import sqlite3
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
DATA = HERE / "data/dm200"
RAW = HERE / "results/dm200"
# For a three-run comparison, the first run supplies the reference traces.
RUNS = {"documind": "run_001", "baseline_a": "run_002", "baseline_b": "run_003"}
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


def source_evidence(prediction):
    """Keep the evidence order used for citation numbers, including repeated chunks."""
    return [dict(id=item["chunkId"], doc=item["docName"], text=item["snippet"], restored=False)
            for item in prediction["sources"]]


def freeze(raw_dir=RAW, runs=RUNS, out=OUT, *, server_timings=False):
    require(len(set(runs.values())) == len(runs), "Run directories must be distinct")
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
        for qid, pred in sorted(by_id.items()):
            question, reference, answerable, source, kind = gold[qid]
            require(question == pred["question"] and answerable == pred["answerable"]
                    and labels[qid] == sorted(pred["gold_pids"]) and bool(labels[qid]) == answerable,
                    f"Question or gold mismatch {system} {qid}")
            require(pred["answer"].strip() and pred["trace_complete"], f"Empty answer/trace {qid}")
            evidence = source_evidence(pred)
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
