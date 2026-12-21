"""Quota-limited AGENT samples. Explicit IDs only, one shot per question, no grading retries."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import fcntl
import json
import os
from pathlib import Path

from judge_dm200 import MODEL, URL, judge
from measure_dm200 import measure
from prepare_judge import lines, require


def append(path, record):
    with path.open("a", encoding="utf-8") as output:
        print(json.dumps(record, ensure_ascii=False), file=output, flush=True)
        os.fsync(output.fileno())


def check_budget(qids, prior):
    require(1 <= len(qids) <= 4 and len(set(qids)) == len(qids), "Select 1–4 distinct questions")
    require(all(1 <= q <= 200 for q in qids), "Invalid DM200 question")
    require(not set(qids).intersection(prior), "Question already reserved, no retries")
    require(len(prior) + len(qids) <= 8, "Eight-question budget exhausted")


def freeze_case(item, pred):
    require(pred["qid"] == item["qid"] and pred["question"] == item["question"], "Wrong question")
    return dict(system="documind", qid=item["qid"], question=item["question"], reference=item["answer"],
                source=item["source"], kind=item["question_type"], gold=sorted(item["pids"]),
                answer=pred["answer"], first_ms=pred["server_ttft_ms"], total_ms=pred["server_duration_ms"],
                evidence=[dict(id=s["chunkId"], doc=s["docName"], text=s["snippet"], restored=False)
                          for s in pred["sources"]])


def collect(out, qids):
    import run_dm200 as dm

    ledger = out / "reservations.jsonl"
    prior = [q for batch in lines(ledger) for q in batch["qids"]] if ledger.exists() else []
    require(prior or not any((out / f"{key}.jsonl").exists() for key in ("predictions", "traces", "grades")),
            "Existing run has no budget ledger")
    check_budget(qids, prior)
    dm.RUN_MODE = "AGENT"
    rows, meta = dm.load_dataset()
    items = {r["qid"]: r for r in rows}
    kb, token, stats, settings = dm.verify_runtime_environment()
    require(settings["rag.jev.agentRoutingEnabled"] and settings["rag.jev.protocol"] == "openai-chat"
            and settings["rag.jev.model"] == settings["ai.chat.deepseek-v4.1-flash.model"] == MODEL
            and settings["rag.jev.url"] == URL == settings["ai.chat.deepseek-v4.1-flash.url"].rstrip("/") + "/chat/completions",
            "Expected local WorkBuddyAI for both JEV and QA")
    # Reserve the entire wave before submitting anything. Even interrupted calls consume their slots.
    append(ledger, dict(qids=qids, kb=kb, stats=stats, model=MODEL, endpoint=URL, concurrency=len(qids),
                        dataset_sha256=meta["dataset_jsonl_sha256"], started=dm.now_iso()))
    cases = []
    with ThreadPoolExecutor(max_workers=len(qids)) as executor:
        jobs = {executor.submit(dm.execute_one_question, items[q], kb, token, "probe", 300, 15): q for q in qids}
        for job in as_completed(jobs):
            q = jobs[job]
            try:
                pred, trace, failures = job.result()
            except Exception as error:
                append(out / "failures.jsonl", dict(qid=q, stage="request", error=type(error).__name__))
                print(q, "request failed", flush=True)
                continue
            append(out / "predictions.jsonl", pred)
            append(out / "traces.jsonl", trace)
            for failure in failures:
                append(out / "failures.jsonl", failure)
            print(q, pred["status"], pred["server_duration_ms"], flush=True)
            if pred["status"] == "SUCCESS":
                case = freeze_case(items[q], pred)
                append(out / "cases.jsonl", case)
                cases.append(case)

    # Keep the judge out of the timed window and reuse the normal blind rubric.
    for row in measure(cases):
        append(out / "retrieval.jsonl", row)
    for case in cases:
        result = judge(case, attempts=1)
        append(out / "grades.jsonl", dict(qid=case["qid"], system="documind", **result))
        print(case["qid"], result.get("correct"), result.get("support"), result.get("errors"), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--qids", type=int, nargs="+", required=True)
    args = parser.parse_args()
    os.umask(0o077)
    args.out.mkdir(parents=True, exist_ok=True)
    with (args.out / "probe.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        collect(args.out, args.qids)
