#!/usr/bin/env python3
"""Replay labelled JSONL against DocuMind's admin endpoint; propose only from adaptation samples."""
import argparse
import json
import os
import math
import time
import sys
from collections import Counter
from urllib.parse import quote
from urllib.request import Request, urlopen


def request(root, path, body):
    headers = {"Authorization": os.environ["DOCUMIND_TOKEN"], "Content-Type": "application/json"}
    req = Request(root + path, json.dumps(body, ensure_ascii=False).encode(), headers)
    with urlopen(req, timeout=300 if path == "/learn" else 120) as response:
        result = json.load(response)
    if result.get("code") != "0":
        raise RuntimeError(result.get("message", "request failed"))
    return result["data"]


def source_key(record):
    return record["docId"], record["chunkId"], record["version"]


def in_prompt(ref, result):
    return source_key(ref) in result["versions"] and any(
        ref["chunkId"] in (citation["contextChunkIds"] or [])
        and ref["quote"] in citation["snippet"] and citation["docId"] == ref["docId"]
        for citation in result["sent"]
    )


def in_pool(ref, candidates, result):
    if source_key(ref) not in result["versions"]:
        return False
    return any(
        c["docId"] == ref["docId"]
        and ref["chunkId"] in ([c["chunkId"]] + (c["matched"] or []) + (c["context"] or []))
        for c in candidates
    )


def replay(root, request_body):
    result = request(root, "/replay", request_body)
    result["versions"] = {source_key(position) for position in result["positions"]}
    return result


def first_complete(groups, predicate):
    return next((group for group in groups if group and all(map(predicate, group))), None)


def stage_of_loss(result, groups):
    if first_complete(groups, lambda r: in_prompt(r, result)):
        return "complete"
    stages = result["stages"]
    for name, reason in (("selected", "prompt"), ("collapsed", "selection"),
                         ("reranked", "context"), ("fused", "rerank")):
        if first_complete(groups, lambda r: in_pool(r, stages.get(name, []), result)):
            return reason
    recalled = [candidate for channel, candidates in stages.items() if "/" in channel
                for candidate in candidates]
    if first_complete(groups, lambda r: in_pool(r, recalled, result)):
        return "fusion"
    return "recall"


def repair_from_sources(sample, group):
    # The adaptation set supplies reviewed public wording. Source shape chooses the index.
    repair = dict(sample.get("repair") or {})
    if not repair.get("searchText"):
        return None
    if "kind" not in repair:
        if len(group) == 1:
            repair["kind"] = "question"
        elif len({r["docId"] for r in group}) == 1:
            repair["kind"] = "interval"
        else:
            repair["kind"] = "wiki"
    if repair["kind"] == "wiki" and not (repair.get("topic") and repair.get("sectionTitle")):
        return None
    return dict(repair, sampleRef=sample["id"],
                sources=[{k: r[k] for k in ("chunkId", "version", "fromCp", "quote")} for r in group])


def learn(api, samples, regression_file):
    with open(regression_file, encoding="utf-8") as stream:
        regression_set = [json.loads(line) for line in stream if line.strip()]
    if any(s.get("split") != "regression" for s in regression_set):
        raise ValueError("regression input must contain only regression samples")
    for sample in samples:
        question = sample["question"]
        questions = list(dict.fromkeys(r["question"] for r in regression_set
                                       if r["kb"] == sample["kb"]
                                       and r["question"].strip().casefold() != question.strip().casefold()))[:3]
        if not questions:
            raise ValueError(f"No regression questions for knowledge base {sample['kb']}")
        root = api.rstrip("/") + "/rag/retrieval-feedback/" + quote(sample["kb"], safe="")
        outcome = request(root, "/learn", {"sampleId": sample["id"], "question": question,
                                           "regressionQueries": questions})
        print(json.dumps(dict(outcome, id=sample["id"]), ensure_ascii=False), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", help="labelled JSONL; source offsets are Unicode code points")
    parser.add_argument("--api", required=True, help="API root including /api/documind")
    parser.add_argument("--kinds", nargs="*", choices=["question", "interval", "wiki"], default=[])
    parser.add_argument("--candidate-budget", type=int, help="same fused-candidate cap in both runs")
    parser.add_argument("--draft", help="evaluate one unpublished patch")
    parser.add_argument("--compare-rescue", action="store_true", help="also replay the baseline with the supplied rescue query")
    parser.add_argument("--learn", action="store_true", help="learn and publish from unlabelled adaptation queries")
    parser.add_argument("--regressions", help="separate JSONL of stable regression questions for --learn")
    parser.add_argument("--propose", action="store_true", help="create drafts from reviewed adaptation samples")
    args = parser.parse_args()
    with open(args.dataset, encoding="utf-8") as stream:
        samples = [json.loads(line) for line in stream if line.strip()]
    if (args.propose or args.learn) and any(s.get("split") != "adapt" for s in samples):
        parser.error("adaptation input must contain only adapt samples")
    if args.learn:
        if args.propose or not args.regressions:
            parser.error("--learn requires --regressions and runs separately from --propose")
        learn(args.api, samples, args.regressions)
        return
    counts = Counter()
    latency = {"baseline": [], "experiment": []}
    for s in samples:
        root = args.api.rstrip("/") + "/rag/retrieval-feedback/" + quote(s["kb"], safe="")
        base = {"question": s["question"], "queries": s.get("queries"), "topK": s.get("topK", 5),
                "candidateBudget": args.candidate_budget}
        groups = s["evidenceGroups"]
        started = time.monotonic()
        baseline = replay(root, dict(base, kinds=[]))
        latency["baseline"].append(1000 * (time.monotonic() - started))
        before = stage_of_loss(baseline, groups) if groups else "unanswerable"
        started = time.monotonic()
        experiment = replay(root, dict(base, kinds=args.kinds, draft=args.draft)) if args.kinds else baseline
        if args.kinds:
            latency["experiment"].append(1000 * (time.monotonic() - started))
        after = stage_of_loss(experiment, groups) if groups else "unanswerable"
        report = {"id": s["id"], "baseline": before, "experiment": after}
        counts["queries"] += 1
        counts["answerable"] += bool(groups)
        if not groups:
            counts["unanswerableWithContext"] += bool(experiment["sent"])
        counts["baselineComplete"] += before == "complete"
        counts["experimentComplete"] += after == "complete"
        counts["gained"] += before != "complete" and after == "complete"
        counts["lost"] += before == "complete" and after != "complete"
        should_propose = args.propose and before == "recall" and s.get("repair")
        if (should_propose or args.compare_rescue) and groups and s.get("rescueQuery"):
            rescue = replay(root, dict(base, queries=[s["rescueQuery"]], kinds=[]))
            group = first_complete(groups, lambda r: in_prompt(r, rescue))
            if args.compare_rescue:
                report["rescue"] = stage_of_loss(rescue, groups)
                counts["rescueQueries"] += 1
                counts["rescueComplete"] += bool(group)
            proposal = repair_from_sources(s, group) if group and should_propose else None
            if proposal:
                report["proposalId"] = request(root, "/proposals", proposal)
                counts["proposed"] += 1
        print(json.dumps(report, ensure_ascii=False))
    summary = dict(counts)
    for name, values in latency.items():
        if values:
            summary[name + "ReplayP95Ms"] = round(sorted(values)[math.ceil(.95 * len(values))-1])
    print(json.dumps(summary), file=sys.stderr)


if __name__ == "__main__":
    main()
