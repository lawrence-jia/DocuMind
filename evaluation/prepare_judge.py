"""Shared DM200 input checks and blind judging cases. No model calls."""
import hashlib
import json
import re

from prepare_dm200 import DATA, LOCK

MODEL = "workbuddy-ai/deepseek-v4.1-flash"
MODE_NAMES = {"QUICK": "Documind快速回答", "AGENT": "Documind智能推理"}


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


def load_dataset():
    manifest = json.loads((DATA / "manifest.json").read_text())
    dataset = DATA / "dataset.jsonl"
    sha = digest(dataset)
    require(sha == manifest["dataset_sha256"] == LOCK["dataset_sha256"], "Dataset changed")
    rows = sorted(lines(dataset), key=lambda q: q["qid"])
    require([q["qid"] for q in rows] == list(range(1, LOCK["questions"] + 1))
            and sum(bool(q["pids"]) for q in rows) == 180, "Unexpected DM200 question set")
    return rows, dict(manifest=manifest, lock=LOCK, dataset_jsonl_sha256=sha,
                      dm200_sqlite_sha256=digest(DATA / "dm200.sqlite"))


def source_evidence(prediction):
    """Keep the evidence order used for citation numbers, including repeated chunks."""
    sources = prediction["sources"]
    require(all(s.get("index", i) == i for i, s in enumerate(sources, 1)), "Unexpected citation order")
    return [dict(id=s["chunkId"], doc=s["docName"], text=s["snippet"], restored=False) for s in sources]


def freeze_case(item, pred, *, server_timings=True):
    qid, gold = item["qid"], sorted(item["pids"])
    require(qid == pred["qid"] and item["question"] == pred["question"]
            and item["answerable"] == pred["answerable"] == bool(gold)
            and gold == sorted(pred["gold_pids"]), f"Question or gold mismatch {qid}")
    return dict(system="documind", qid=qid, question=item["question"], reference=item["answer"],
                source=item["source"], kind=item["question_type"], gold=gold,
                answer=pred["answer"], evidence=source_evidence(pred),
                first_ms=pred["server_ttft_ms" if server_timings else "client_ttft_ms"],
                total_ms=pred["server_duration_ms" if server_timings else "client_latency_ms"])


def cases_for(items, attempts, *, server_timings=False):
    ok = [p for p in attempts if p["status"] == "SUCCESS"]
    by_id = {p["qid"]: p for p in ok}
    require(all(p["qid"] in items for p in attempts), "Unknown question")
    require(len(ok) == len(items) and by_id.keys() == items.keys(), "Incomplete or duplicate answers")
    for qid, pred in sorted(by_id.items()):
        require(pred["answer"].strip() and pred["trace_complete"], f"Empty answer/trace {qid}")
        case = freeze_case(items[qid], pred, server_timings=server_timings)
        require(all(re.fullmatch(r"dm200_\d{3}\.md", e["doc"]) and e["text"].strip()
                    for e in case["evidence"]), f"Unexpected evidence {qid}")
        first, total = case["first_ms"], case["total_ms"]
        require(first is not None and total is not None and 0 <= first <= total, f"Invalid timing {qid}")
        yield case


def check_agent(cfg, ok, traces):
    settings = cfg["active_settings"]
    require(settings["rag.jev.enabled"] and settings["rag.jev.agentRoutingEnabled"]
            and cfg["models"]["chat"] == cfg["models"]["jev"] == MODEL,
            "Expected WorkBuddyAI DeepSeek for both JEV and AGENT")
    require(len({r["conversation_id"] for r in ok if r.get("conversation_id")}) == len(ok),
            "Expected one independent successful conversation per question")
    tasks = {r["task_id"]: r["qid"] for r in ok}
    require(len(tasks) == len(ok) and all(tasks), "Missing or duplicate AGENT task")
    matched = set()
    for trace in traces:
        task = trace["task_id"]
        if task in tasks:
            require(task not in matched and trace["qid"] == tasks[task] and any(
                n["nodeType"] == "AGENT" and n["status"] == "SUCCESS" and (n.get("extra") or {}).get("jevDecisions")
                for n in trace["nodes"]), "Missing AGENT task or JEV trace")
            matched.add(task)
    require(matched == tasks.keys(), "Missing AGENT task or JEV trace")


def freeze(base, *, server_timings=False):
    """Validate a single run before creating its judged directory."""
    for name in ("config.json", "predictions.jsonl", "traces.jsonl"):
        require((base / name).is_file(), f"Missing raw run file: {base / name}")
    require(not (base / "cases.jsonl").exists(), "Use a new run directory, not a flat archive or probe")
    cfg = json.loads((base / "config.json").read_text())
    mode = cfg["execution"]["mode"]
    require(mode in MODE_NAMES, "Unexpected chat mode")
    items, meta = load_dataset()
    hashes = {"dm200.sqlite": meta["dm200_sqlite_sha256"], "dataset.jsonl": meta["dataset_jsonl_sha256"]}
    require(all(meta[k] == cfg["dataset"][k] for k in ("dm200_sqlite_sha256", "dataset_jsonl_sha256")),
            "Different dataset")
    raw = list(lines(base / "predictions.jsonl"))
    cases = list(cases_for({q["qid"]: q for q in items}, raw, server_timings=server_timings))
    if mode == "AGENT":
        check_agent(cfg, [p for p in raw if p["status"] == "SUCCESS"], lines(base / "traces.jsonl"))
    audit = dict(run=base.name, mode=mode, attempts=len(raw), success=len(cases),
                 failed_qids=[p["qid"] for p in raw if p["status"] != "SUCCESS"],
                 predictions_sha256=digest(base / "predictions.jsonl"), traces_sha256=digest(base / "traces.jsonl"))
    manifest = dict(hashes=hashes, systems={"documind": audit}, timing_source="server" if server_timings else "client")
    return cases, manifest
