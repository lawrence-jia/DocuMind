"""Collect one real AGENT turn per DM200 question, then use the standard retrieval and answer graders."""
import argparse
import fcntl
import getpass
import json
import os
from pathlib import Path
import re

from compare_agent import observation, request
from measure_dm200 import measure
from prepare_judge import DATA, HERE, digest, lines, require, write
from report_dm200 import load, review_page, save_csv, summarize


def collect(out, items, port, kb, retry):
    path = out / "predictions.jsonl"
    prior = list(lines(path)) if path.exists() else []
    done = {r["qid"] for r in prior if r["finish"] == "finish" or not retry}
    todo = [q for q in items if q not in done]
    if not todo:
        return
    require(not (out / "manifest.json").exists(), "Run is frozen")
    token = os.getenv("DOCUMIND_TOKEN") or getpass.getpass("DocuMind token: ")
    with path.open("a") as log:
        for qid in todo:
            timing = {}
            ms, answer, sources = request(port, token, kb, items[qid]["question"], timing)
            obs = observation("agent", items[qid], ms, answer, sources)
            status = "finish" if answer and answer.strip() else "error"
            row = dict(qid=qid, ms=ms, finish=status, answer=answer, evidence=obs["evidence"],
                       refs=sorted(obs["refs"]), **timing)
            print(json.dumps(row, ensure_ascii=False), file=log, flush=True)
            print(qid, ms, status, flush=True)


def cases_for(items, attempts):
    ok = [r for r in attempts if r["finish"] == "finish"]
    ids = [r["qid"] for r in ok]
    require(all(r["qid"] in items for r in attempts), "Unknown question")
    require(len(set(ids)) == len(ids), "Duplicate successful answers")
    require(set(ids) == set(items), f"Missing successes for {sorted(set(items) - set(ids))}")
    for row in sorted(ok, key=lambda r: r["qid"]):
        qid = row["qid"]
        item = items[qid]
        evidence = row["evidence"]
        require(row["answer"].strip() and 0 <= row["ttft"] <= row["ms"], f"Invalid response {qid}")
        require(all(re.fullmatch(r"dm200_\d{3}\.md", e["doc"]) and e["text"].strip()
                    and not e["restored"] for e in evidence), f"Unexpected evidence {qid}")
        require(all(1 <= n <= len(evidence) for n in row["refs"]), f"Unknown citation {qid}")
        yield dict(qid=qid, system="agent", question=item["question"], reference=item["answer"],
                   source=item["source"], kind=item["question_type"], gold=sorted(item["pids"]),
                   answer=row["answer"], evidence=evidence, refs=row["refs"],
                   first_ms=row["ttft"], total_ms=row["ms"])


def freeze(out, items, hashes, data):
    attempts = list(lines(out / "predictions.jsonl"))
    cases = list(cases_for(items, attempts))
    manifest = dict(hashes=hashes, attempts=len(attempts), success=len(cases),
                    failed_qids=[r["qid"] for r in attempts if r["finish"] != "finish"],
                    predictions_sha256=digest(out / "predictions.jsonl"))
    for name, rows in [("cases", cases), ("retrieval", measure(cases, data))]:
        path = out / f"{name}.jsonl"
        text = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)
        require(not path.exists() or path.read_text() == text, f"{name} changed")
        write(path, text)
        manifest[f"{name}_sha256"] = digest(path)
    path = out / "manifest.json"
    require(not path.exists() or json.loads(path.read_text()) == manifest, "Manifest changed")
    write(path, json.dumps(manifest, indent=2) + "\n")
    print("Frozen", len(cases), "answers in", out)


def report(out):
    rows, audit, usage = load(out, expected=200)
    require({r["qid"] for r in rows if r["system"] == "agent"} == set(range(1, 201)), "Incomplete AGENT run")
    for key in ("predictions", "retrieval"):
        require(audit[f"{key}_sha256"] == digest(out / f"{key}.jsonl"), f"{key} changed")
    stats = summarize(rows, audit)
    stats["fully_cited"] = sum(bool(r["gold"]) and r["cited"] == r["gold"] for r in rows)
    stats["judge_usage"] = usage
    write(out / "summary.json", json.dumps(stats, ensure_ascii=False, indent=2) + "\n")
    save_csv(out / "results.csv", rows)
    write(out / "review.html", review_page(rows, out, {"agent": "DocuMind · AGENT"}))
    print(out / "summary.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["run", "freeze", "report"])
    parser.add_argument("--data-dir", type=Path, default=DATA)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--port", type=int)
    parser.add_argument("--kb-id")
    parser.add_argument("--retry-failed", action="store_true", help="Append new attempts only for missing successes")
    args = parser.parse_args()
    os.umask(0o077)
    out, data = args.out.resolve(), args.data_dir.resolve()
    out.mkdir(parents=True, exist_ok=True)
    with (out / "agent.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.stage == "report":
            return report(out)
        hashes = {name: digest(data / name) for name in ("dm200.sqlite", "dataset.jsonl")}
        require(hashes["dataset.jsonl"] == json.loads((HERE / "dm200.lock.json").read_text())["dataset_sha256"],
                "Dataset changed")
        items = {x["qid"]: x for x in lines(data / "dataset.jsonl")}
        require(set(items) == set(range(1, 201)) and sum(bool(x["pids"]) for x in items.values()) == 180,
                "Unexpected dataset")
        if args.stage == "run":
            require(args.kb_id and args.port, "Missing --kb-id or --port")
            cfg = json.dumps(dict(mode="AGENT", port=args.port, kb=args.kb_id, hashes=hashes), indent=2) + "\n"
            path = out / "config.json"
            require((not path.exists() and not (out / "predictions.jsonl").exists())
                    or (path.exists() and path.read_text() == cfg), "Cannot mix runs")
            write(path, cfg)
            collect(out, items, args.port, args.kb_id, args.retry_failed)
        freeze(out, items, hashes, data)


if __name__ == "__main__":
    main()
