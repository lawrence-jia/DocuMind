"""Freeze one recorded DM200 run and measure retrieval offline."""
import argparse
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import unicodedata

from prepare_dm200 import DATA
from prepare_judge import freeze, lines, require, write

WIDTH = 32


def normalize(text):
    text = re.sub(r"(?im)^#+\s*Passage\s+\d+\s*$", "\n", text)
    return "".join(unicodedata.normalize("NFKC", text).casefold().split())


def windows(text, size):
    for i in range(len(text) - size + 1):
        yield text[i:i + size]


def passage_hits(cases, data_dir=DATA):
    """Require a continuous, unique body match in the same uploaded file. A title alone never suffices."""
    slots = defaultdict(list)
    for case in cases:
        for index, item in enumerate(case["evidence"], 1):
            slots[item["doc"]].append((case, index, item))
    with sqlite3.connect((data_dir / "dm200.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        for part, candidates in slots.items():
            bodies = {pid: normalize(body) for pid, body in db.execute(
                "select pid,body from passages where part=? order by pid", (part,))}
            require(bodies, f"Unknown part {part}")
            full = "\0".join(bodies.values())
            search = defaultdict(list)
            for case, index, item in candidates:
                for pid in case["gold"]:
                    if pid in bodies:
                        search[pid].append((case, index, item))
            for pid, probes in search.items():
                body = bodies[pid]
                n = min(WIDTH, len(body))
                require(n, f"Blank passage {pid}")
                anchors = set(windows(body, n))
                checked = {}
                for case, index, item in probes:
                    for token in windows(normalize(item["text"]), n):
                        if token not in anchors:
                            continue
                        if token not in checked:
                            checked[token] = full.count(token) == 1
                        if checked[token]:
                            yield case["system"], case["qid"], pid, index, item["restored"]
                            break


def quick_traces(base, cases):
    predictions = [p for p in lines(base / "predictions.jsonl") if p["status"] == "SUCCESS"]
    ids = {p["task_id"]: p["qid"] for p in predictions}
    cases = {c["qid"]: c for c in cases}
    files = {i["docId"]: i["docName"] for p in predictions for i in p["sources"]}
    offsets = defaultdict(list)
    with sqlite3.connect((DATA / "dm200.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        positions = defaultdict(int)
        for pid, name, text in db.execute("select pid,part,body from passages order by part,pid"):
            start = positions[name] + len(f"## Passage {pid}\n\n")
            body = text.replace("\x00", "").replace("\ufeff", "")
            end = start + len(body.encode("utf-16-le")) // 2  # Java string offsets
            offsets[name].append((pid, start, end))
            positions[name] = end + 2
    details = {}
    for t in lines(base / "traces.jsonl"):
        if t["task_id"] not in ids:
            continue
        q = t["qid"]
        require(q == ids[t["task_id"]] and q not in details, f"Trace mismatch {q}")
        nodes = {n["nodeType"]: n["extra"] for n in t["nodes"]}
        extra = nodes["RETRIEVAL"]
        case = cases[q]
        sent = [(i["chunkId"], i["snippet"]) for i in nodes.get("PROMPT", {}).get("sent", [])]
        require(sent == [(i["id"], i["text"]) for i in case["evidence"]], f"Prompt mismatch {q}")
        rounds = extra["rounds"]
        lookup = {i["chunkId"]: i for i in extra["positions"]}
        def labels(seq):
            result = set()
            for label in seq:
                cid = label.split("/")[1].split("@")[0]
                pos = lookup.get(cid)
                if not pos or pos["docId"] not in files:
                    return None
                for pid, start, end in offsets[files[pos["docId"]]]:
                    if pid in case["gold"] and min(end, pos["endOffset"]) - max(start, pos["startOffset"]) >= WIDTH:
                        result.add(pid)
            return sorted(result)
        initial = [r for r in rounds if r["action"] in ("QUICK", "EXPAND")][-1]
        details[q] = dict(actions=[r["action"] for r in rounds], stop=extra["stopReason"],
                          followup=any(r["action"] in ("PLAN_SEARCH", "SEARCH") for r in rounds),
                          before=labels(initial["selected"]), after=labels(rounds[-1]["selected"]))
    require(details.keys() == cases.keys(), "Missing per-task trace")
    return details


def citation_indices(answer):
    """Explicit citation numbers for diagnostics only. Never change the blind judge input."""
    return {int(i) for i in re.findall(r"[\[【](?:来源)?(\d{1,4})[\]】]", answer or "")}


def measure(cases, data_dir=DATA, traces=None):
    hits = defaultdict(list)
    for system, qid, pid, rank, restored in passage_hits(cases, data_dir):
        hits[system, qid].append((pid, rank, restored))
    rows = []
    for case in cases:
        system, qid, gold = case["system"], case["qid"], case["gold"]
        found = hits[system, qid]
        top = sorted({p for p, rank, _ in found if rank <= 5})
        all_ids = sorted({p for p, _, _ in found})
        result = dict(system=system, qid=qid, top5=top, covered=all_ids,
                      observed_only=sorted({p for p, _, restored in found if not restored}),
                      blocks=len(case["evidence"]), chars=sum(len(e["text"]) for e in case["evidence"]))
        refs = citation_indices(case["answer"])
        result["cited"] = sorted({p for p, rank, _ in found if rank in refs})
        if gold:
            result.update(recall5=len(top) / len(gold), complete5=len(top) == len(gold),
                          mrr5=max((1 / r for _, r, _ in found if r <= 5), default=0),
                          coverage=len(all_ids) / len(gold))
        if traces is not None:
            result["trace"] = traces[qid]
        rows.append(result)
    return rows


def prepare(base, server_timings=False):
    cases, manifest = freeze(base, server_timings=server_timings)
    audit = manifest["systems"]["documind"]
    traces = quick_traces(base, cases) if audit["mode"] == "QUICK" else None
    out = base / "judged"
    records = {"cases": cases, "retrieval": measure(cases, traces=traces)}
    outputs = {}
    for name, rows in records.items():
        text = "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows)
        outputs[out / f"{name}.jsonl"] = text
        manifest[name + "_sha256"] = hashlib.sha256(text.encode()).hexdigest()
    outputs[out / "manifest.json"] = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    for path, text in outputs.items():
        require(not path.exists() or path.read_text() == text, f"Existing {path.name} differs")
    out.mkdir(exist_ok=True)
    for path, text in outputs.items():
        if not path.exists():
            write(path, text)
    print("Frozen and measured", len(cases), "answers in", out)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="Run directory containing predictions and traces")
    parser.add_argument("--server-timings", action="store_true", help="Freeze server rather than client timings")
    args = parser.parse_args()
    os.umask(0o077)
    prepare(args.out.resolve(), args.server_timings)
