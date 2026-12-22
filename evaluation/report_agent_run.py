"""Use the DM200 rubric on the AGENT predictions and traces recorded by run_dm200.py."""
import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
from statistics import mean

from judge_dm200 import MODEL
from measure_dm200 import measure
from prepare_judge import digest, freeze, lines, require, write
from report_dm200 import load, quantile, review_page, save_csv, summarize


def check_run(base):
    cfg = json.loads((base / "config.json").read_text())
    settings = cfg["active_settings"]
    require(cfg["execution"]["mode"] == "AGENT" and settings["rag.jev.enabled"]
            and settings["rag.jev.agentRoutingEnabled"] and cfg["models"]["chat"] == cfg["models"]["jev"] == MODEL,
            "Expected WorkBuddyAI DeepSeek for both JEV and AGENT")
    ok = [r for r in lines(base / "predictions.jsonl") if r["status"] == "SUCCESS"]
    require(len(ok) == len({r["conversation_id"] for r in ok if r.get("conversation_id")}) == 200,
            "Expected one independent successful conversation per question")
    tasks = {r["task_id"]: r["qid"] for r in ok}
    matched = [t for t in lines(base / "traces.jsonl") if t["task_id"] in tasks]
    require(len(tasks) == len(matched) == 200 and {t["task_id"] for t in matched} == tasks.keys()
            and all(t["qid"] == tasks[t["task_id"]] and any(
                n["nodeType"] == "AGENT" and n["status"] == "SUCCESS" and n["extra"]["jevDecisions"]
                for n in t["nodes"]) for t in matched), "Missing AGENT task or JEV trace")


def prepare(base, server_timings):
    check_run(base)
    out = base / "judged"
    freeze(base.parent, {"documind": base.name}, out, server_timings=server_timings)
    rows = measure(list(lines(out / "cases.jsonl")))
    write(out / "retrieval.jsonl", "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows))


def latency(seconds):
    return dict(n=len(seconds), mean=mean(seconds), p50=quantile(seconds, .50), p95=quantile(seconds, .95))


def timings(attempts):
    result = {}
    for name, key in [("client", "client_latency_ms"), ("server", "server_duration_ms")]:
        by_question = defaultdict(list)
        success, missing = [], []
        for r in attempts:
            ms = r.get(key)
            by_question[r["qid"]].append(ms)
            if r["status"] == "SUCCESS":
                if ms is None:
                    missing.append(r["qid"])
                else:
                    success.append(ms / 1000)
        first = [a[0] / 1000 for a in by_question.values() if a[0] is not None]
        cumulative = [sum(a) / 1000 for a in by_question.values() if None not in a]
        if success:
            result[name] = dict(success=latency(success), missing_success=sorted(missing),
                                first_attempt=latency(first) if first else None,
                                with_retries=latency(cumulative) if cumulative else None)
    return result


def report(base):
    out = base / "judged"
    rows, manifest, usage = load(out, expected=200)
    audit = manifest["systems"]["documind"]
    for key in ("predictions", "traces"):
        require(digest(base / f"{key}.jsonl") == audit[f"{key}_sha256"], f"Changed {key}")
    stats = summarize(rows, audit)
    stats.update(judge_usage=usage, seconds=timings(list(lines(base / "predictions.jsonl"))),
                 csv_timing=manifest.get("timing_source", "client"),
                 grounded_hits=sum(r["grounded"] for r in rows if r["gold"]))
    write(base / "summary.json", json.dumps(stats, ensure_ascii=False, indent=2) + "\n")
    save_csv(base / "results.csv", rows)
    write(base / "review.html", review_page(rows, out, {"documind": "DocuMind 智能推理"}))
    print(stats["seconds"], stats["grounded_hits"], stats["unanswerable"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["freeze", "report"])
    parser.add_argument("--out", type=Path, required=True, help="AGENT run directory containing predictions.jsonl")
    parser.add_argument("--server-timings", action="store_true", help="Use server trace timing for every frozen case")
    args = parser.parse_args()
    os.umask(0o077)
    if args.stage == "freeze":
        prepare(args.out.resolve(), args.server_timings)
    else:
        report(args.out.resolve())
