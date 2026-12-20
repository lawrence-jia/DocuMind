"""Compare two local AGENT endpoints on a fixed DM200 sample. CSV contains no prompts or model output."""
import argparse
import csv
import getpass
import http.client
import json
import os
from pathlib import Path
import re
from statistics import median
import sys
import time
import uuid

from measure_dm200 import passage_hits
from prepare_judge import DATA, HERE, digest, lines, require

SYSTEMS = ("baseline", "candidate")


def read_reply(stream, timing=None):
    event, answer, sources = "", "", []
    for raw in stream:
        line = raw.decode().strip()
        if line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:"):
            value = json.loads(line[5:])
            if timing is not None and event == "meta":
                timing["task"] = value.get("taskId")
            if event == "message":
                answer += value.get("delta", "")
            elif event == "snapshot":
                answer = value["content"]
            elif event == "sources":
                sources = value["sources"]
            elif event == "finish" and value.get("status", "SUCCESS") == "SUCCESS":
                return answer, sources
            elif event in ("error", "cancel", "replaced"):
                break
            if timing is not None and answer and "first" not in timing:
                timing["first"] = time.monotonic()
    return None, []


def request(port, token, kb, question, timing=None):
    body = json.dumps(dict(mode="AGENT", requestId=uuid.uuid4().hex, kbIds=[kb], question=question))
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=160)
    begin = time.monotonic()
    try:
        conn.request("POST", "/api/documind/rag/v3/chat", body,
                     {"Authorization": token, "Content-Type": "application/json", "Accept": "text/event-stream"})
        with conn.getresponse() as resp:
            require(resp.status == 200 and resp.headers.get_content_type() == "text/event-stream",
                    f"Expected chat SSE on port {port}, received HTTP {resp.status}")
            answer, sources = read_reply(resp, timing)
    except ConnectionRefusedError:
        raise SystemExit(f"Cannot reach DocuMind on port {port}") from None
    except (OSError, http.client.HTTPException) as exc:
        print(f"Port {port} failed: {type(exc).__name__}", file=sys.stderr)
        answer, sources = None, []
    finally:
        conn.close()
    if timing is not None and "first" in timing:
        timing["ttft"] = round((timing.pop("first") - begin) * 1000)
    return round((time.monotonic() - begin) * 1000), answer, sources


def observation(system, item, ms, answer, sources):
    refs = {int(i) for i in re.findall(r"[\[【](?:来源)?(\d+)[\]】]", answer or "")}
    evidence = [dict(doc=s["docName"], text=s["snippet"], restored=False) for s in sources]
    require([s["index"] for s in sources] == list(range(1, len(sources) + 1)), "Unexpected citation order")
    require(all(1 <= i <= len(evidence) for i in refs), "Citation outside the returned sources")
    state = "failed" if answer is None else "cited" if refs else "no-citation"
    return dict(system=system, qid=item["qid"], gold=item["pids"], evidence=evidence, refs=refs,
                ms=ms, result=state, available=set(), cited=set())


def report(cases, data_dir):
    index = {(c["system"], c["qid"]): c for c in cases}
    for system, qid, pid, number, _ in passage_hits(cases, data_dir):
        case = index[system, qid]
        case["available"].add(pid)
        if number in case["refs"]:
            case["cited"].add(pid)
    out = csv.writer(sys.stdout, lineterminator="\n")
    out.writerow(["qid", "system", "ms", "result", "gold_count", "gold_in_sources", "gold_cited"])
    for c in cases:
        out.writerow([c["qid"], c["system"], c["ms"], c["result"], len(c["gold"]), len(c["available"]), len(c["cited"])])
    complete = {(c["system"], c["qid"]) for c in cases if c["gold"] and set(c["gold"]) == c["cited"]}
    common = {qid for _, qid in complete if all((s, qid) in complete for s in SYSTEMS)}
    for system in SYSTEMS:
        rows = [c for c in cases if c["system"] == system]
        gold = [c for c in rows if c["gold"]]
        print(system, "p50_ms", median(c["ms"] for c in rows),
              "completed", sum(c["result"] != "failed" for c in rows), "/", len(rows),
              "fully_cited", sum((system, c["qid"]) in complete for c in gold), "/", len(gold),
              "paired_fully_cited", len(common),
              "paired_p50_ms", median(index[system, i]["ms"] for i in common) if common else None, file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ports", nargs=2, type=int, required=True, metavar=("BASELINE", "CANDIDATE"))
    parser.add_argument("--kb-id", required=True)
    parser.add_argument("--data-dir", type=Path, default=DATA)
    args = parser.parse_args()
    require(len(set(args.ports)) == 2, "Use two different ports")
    data = args.data_dir.resolve()
    require((data / "dm200.sqlite").is_file(), "Missing DM200 corpus")
    dataset = data / "dataset.jsonl"
    require(digest(dataset) == json.loads((HERE / "dm200.lock.json").read_text())["dataset_sha256"], "Dataset changed")
    items = {item["qid"]: item for item in lines(dataset)}
    token = os.getenv("DOCUMIND_TOKEN") or getpass.getpass("DocuMind token: ")
    endpoints = list(zip(SYSTEMS, args.ports))
    cases = []
    for step, qid in enumerate([1, *range(5, 200, 10)]):
        item = items[qid]
        for system, port in endpoints:
            result = request(port, token, args.kb_id, item["question"])
            if step:  # Each instance gets the same unmeasured warm-up.
                cases.append(observation(system, item, *result))
        endpoints.reverse()
    report(cases, data)


if __name__ == "__main__":
    main()
