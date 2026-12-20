"""Recompute retrieval and pipeline diagnostics directly from recorded evidence and the frozen corpus."""
from collections import defaultdict
import json
import re
import sqlite3
import unicodedata

from prepare_judge import DATA, RAW, OUT, RUNS, digest, lines, require, write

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


def dm_traces(cases):
    base = RAW / RUNS["documind"]
    config = json.loads((base / "config.json").read_text())
    if config.get("execution", {}).get("mode") == "AGENT":
        ids = {v["task_id"]: v["qid"] for v in lines(base / "predictions.jsonl") if v["status"] == "SUCCESS"}
        details = {}
        for t in lines(base / "traces.jsonl"):
            if t["task_id"] not in ids:
                continue
            qid = ids[t["task_id"]]
            agent_nodes = [n for n in t.get("nodes", []) if n.get("nodeType") == "AGENT"]
            extra = agent_nodes[-1].get("extra") if agent_nodes else {}
            details[qid] = dict(actions=["AGENT"], stop=extra.get("stopReason"),
                                followup=False, before=None, after=None)
        cases = {c["qid"] for c in cases if c["system"] == "documind"}
        require(details.keys() == cases, "Missing per-task Agent trace")
        return details
    ids = {v["task_id"]: v["qid"] for v in lines(base / "predictions.jsonl") if v["status"] == "SUCCESS"}
    cases = {c["qid"]: c for c in cases if c["system"] == "documind"}
    files = {i["docId"]: i["docName"] for v in lines(base / "predictions.jsonl")
             if v["status"] == "SUCCESS" for i in v["sources"]}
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
        sent = [(i["chunkId"], i["snippet"]) for i in nodes["PROMPT"]["sent"]]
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
        if "refs" in case:
            result["cited"] = sorted({p for p, rank, _ in found if rank in case["refs"]})
        if gold:
            result.update(recall5=len(top) / len(gold), complete5=len(top) == len(gold),
                          mrr5=max((1 / r for _, r, _ in found if r <= 5), default=0),
                          coverage=len(all_ids) / len(gold))
        if traces is not None and system == "documind":
            result["trace"] = traces[qid]
        rows.append(result)
    return rows


def main():
    manifest = json.loads((OUT / "manifest.json").read_text())
    require(digest(OUT / "cases.jsonl") == manifest["cases_sha256"], "Changed input")
    require(digest(DATA / "dm200.sqlite") == manifest["hashes"]["dm200.sqlite"], "Changed corpus")
    for name, src in manifest["systems"].items():
        for item in ["predictions", "traces"]:
            require(digest(RAW / RUNS[name] / (item + ".jsonl")) == src[item + "_sha256"], "Changed raw file")
    cases = list(lines(OUT / "cases.jsonl"))
    traces = dm_traces(cases)
    rows = measure(cases, traces=traces)
    write(OUT / "retrieval.jsonl", "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows))
    print("Measured", len(rows), "records. Unresolved pre/post offsets:",
          [q for q, v in traces.items() if v["before"] is None or v["after"] is None])


if __name__ == "__main__":
    main()
