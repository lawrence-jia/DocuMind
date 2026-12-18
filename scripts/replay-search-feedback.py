#!/usr/bin/env python3
"""Replay labelled JSONL against DocuMind's admin endpoint; propose only from adaptation samples."""
import argparse
import json
import math
import os
import sys
import time
from collections import Counter
from urllib.parse import quote
from urllib.request import Request, urlopen

LEARN_STATUSES = (
    "published",
    "no_expansion",
    "no_verified_gain",
    "replay_rejected",
    "capacity_or_existing",
)


def request(root, path, body):
    headers = {"Authorization": os.environ["DOCUMIND_TOKEN"], "Content-Type": "application/json"}
    req = Request(root + path, json.dumps(body, ensure_ascii=False).encode(), headers)
    with urlopen(req, timeout=300 if path in ("/learn", "/replay") else 120) as response:
        result = json.load(response)
    if result.get("code") != "0":
        raise RuntimeError(result.get("message", "request failed"))
    return result["data"]


def source_key(record):
    return record["docId"], record["chunkId"], record["version"]


def map_doc(doc_id, doc_map):
    if not doc_map:
        return doc_id
    return doc_map.get(doc_id, doc_id)


def dedup_doc_ids(items, doc_map=None):
    seen = set()
    ordered = []
    for item in items or ():
        doc_id = item.get("docId")
        if not doc_id:
            continue
        mapped = map_doc(doc_id, doc_map)
        if mapped not in seen:
            seen.add(mapped)
            ordered.append(mapped)
    return ordered


def ndcg_at_k(ranked_ids, qrels, k=10):
    positives = sorted((rel for rel in qrels.values() if rel > 0), reverse=True)[:k]
    if not positives:
        return 0.0
    idcg = sum(rel / math.log2(rank + 1) for rank, rel in enumerate(positives, 1))
    if idcg <= 0.0:
        return 0.0
    dcg = sum(
        qrels.get(doc_id, 0) / math.log2(rank + 1)
        for rank, doc_id in enumerate(ranked_ids[:k], 1)
        if qrels.get(doc_id, 0) > 0
    )
    return dcg / idcg


def recall_at_k(ranked_ids, qrels, k=30):
    positives = {doc_id for doc_id, rel in qrels.items() if rel > 0}
    if not positives:
        return 0.0
    return len(set(ranked_ids[:k]) & positives) / len(positives)


def hit_at_k(ranked_ids, qrels, k=5):
    return 1.0 if any(qrels.get(doc_id, 0) > 0 for doc_id in ranked_ids[:k]) else 0.0


def stage_name(key):
    # A query can have several channels or be repeated at greater depth.
    name = key.removeprefix("followUp/")
    base, _, suffix = name.rpartition("/")
    return base if base and suffix.isdigit() else name


def stage_items(stages, name):
    if name == "selected":
        return stages.get("followUp/selected", stages.get("selected", []))
    return [item for key, items in stages.items() if stage_name(key) == name for item in items]


def qrels_metrics(result, qrels, doc_map=None):
    stages = result.get("stages") or {}
    fused_ids = dedup_doc_ids(stage_items(stages, "fused"), doc_map)
    if "followUp/selected" in stages or len(result.get("rounds", [])) > 1:
        ranking = stage_items(stages, "selected")
    else:
        ranking = stages.get("collapsed") or stages.get("selected") or []
    ranked_ids = dedup_doc_ids(ranking, doc_map)
    sent_ids = dedup_doc_ids(result.get("sent", []), doc_map)
    return {
        "ndcg10": round(ndcg_at_k(ranked_ids, qrels, 10), 6),
        "recall30": round(recall_at_k(fused_ids, qrels, 30), 6),
        "hit5": round(hit_at_k(sent_ids, qrels, 5), 6),
    }


def percentile_ms(values, ratio):
    if not values:
        return None
    ordered = sorted(values)
    index = max(0, math.ceil(ratio * len(ordered)) - 1)
    return round(ordered[index])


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
        if first_complete(groups, lambda r: in_pool(r, stage_items(stages, name), result)):
            return reason
    recalled = [candidate for channel, candidates in stages.items() if "/" in stage_name(channel)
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


def _new_bucket():
    return {
        "counts": Counter(),
        "qrelsBaseline": [],
        "qrelsExperiment": [],
    }


def _update_bucket(bucket, answerable, base_ok, exp_ok, gained, lost,
                   feedback_fired, feedback_hit, base_m, exp_m):
    c = bucket["counts"]
    c["queries"] += 1
    c["answerable"] += int(answerable)
    c["baselineComplete"] += int(base_ok)
    c["experimentComplete"] += int(exp_ok)
    c["gained"] += int(gained)
    c["lost"] += int(lost)
    c["feedbackFired"] += int(feedback_fired)
    c["feedbackHit"] += int(feedback_hit)
    if base_m is not None and exp_m is not None:
        bucket["qrelsBaseline"].append(base_m)
        bucket["qrelsExperiment"].append(exp_m)


def _finalize_bucket(bucket):
    out = dict(bucket["counts"])
    base_list = bucket["qrelsBaseline"]
    exp_list = bucket["qrelsExperiment"]
    if base_list:
        n = len(base_list)
        out["qrelsQueries"] = n
        out["baselineNdcg10"] = round(sum(m["ndcg10"] for m in base_list) / n, 6)
        out["experimentNdcg10"] = round(sum(m["ndcg10"] for m in exp_list) / n, 6)
        out["baselineRecall30"] = round(sum(m["recall30"] for m in base_list) / n, 6)
        out["experimentRecall30"] = round(sum(m["recall30"] for m in exp_list) / n, 6)
        out["baselineHit5"] = round(sum(m["hit5"] for m in base_list) / n, 6)
        out["experimentHit5"] = round(sum(m["hit5"] for m in exp_list) / n, 6)
    return out


def evaluate(api, samples, kinds, draft=None, candidate_budget=None, top_k=None,
             compare_rescue=False, propose=False, doc_map=None, emit_per_sample=True):
    counts = Counter()
    latency = {"baseline": [], "experiment": []}
    qrels_baseline = []
    qrels_experiment = []
    touched_buckets = {}
    tag_buckets = {}

    for s in samples:
        root = api.rstrip("/") + "/rag/retrieval-feedback/" + quote(s["kb"], safe="")
        effective_top_k = top_k if top_k is not None else s.get("topK")
        base = {"question": s["question"], "queries": s.get("queries"), "topK": effective_top_k,
                "candidateBudget": candidate_budget}
        groups = s.get("evidenceGroups") or []
        qrels = s.get("qrels") or {}

        started = time.monotonic()
        baseline = replay(root, dict(base, kinds=[]))
        latency["baseline"].append(1000 * (time.monotonic() - started))

        started = time.monotonic()
        experiment = replay(root, dict(base, kinds=kinds, draft=draft)) if kinds else baseline
        if kinds:
            latency["experiment"].append(1000 * (time.monotonic() - started))

        base_m = qrels_metrics(baseline, qrels, doc_map) if qrels else None
        exp_m = qrels_metrics(experiment, qrels, doc_map) if qrels else None

        if groups:
            before = stage_of_loss(baseline, groups)
            after = stage_of_loss(experiment, groups)
            answerable = True
            base_ok = before == "complete"
            exp_ok = after == "complete"
            gained = not base_ok and exp_ok
            lost = base_ok and not exp_ok
        elif qrels:
            has_pos = any(v > 0 for v in qrels.values())
            answerable = has_pos
            if has_pos:
                base_ok = base_m["hit5"] > 0
                exp_ok = exp_m["hit5"] > 0
                before = "complete" if base_ok else "miss"
                after = "complete" if exp_ok else "miss"
                gained = not base_ok and exp_ok
                lost = base_ok and not exp_ok
            else:
                before = "unanswerable"
                after = "unanswerable"
                base_ok = False
                exp_ok = False
                gained = False
                lost = False
        else:
            before = "unanswerable"
            after = "unanswerable"
            answerable = False
            base_ok = False
            exp_ok = False
            gained = False
            lost = False

        fb_candidates = stage_items(experiment.get("stages") or {}, f"{s['kb']}/feedback")
        feedback_fired = bool(fb_candidates)
        if groups:
            feedback_hit = any(in_pool(ref, fb_candidates, experiment)
                               for group in groups for ref in group)
        elif qrels:
            feedback_hit = any(qrels.get(map_doc(c.get("docId"), doc_map), 0) > 0
                               for c in fb_candidates)
        else:
            feedback_hit = False

        report = {
            "id": s["id"],
            "baseline": before,
            "experiment": after,
            "feedbackFired": feedback_fired,
            "feedbackHit": feedback_hit,
        }
        if base_m is not None:
            report["baselineMetrics"] = base_m
            report["experimentMetrics"] = exp_m
            qrels_baseline.append(base_m)
            qrels_experiment.append(exp_m)

        counts["queries"] += 1
        counts["answerable"] += int(answerable)
        if not answerable:
            counts["unanswerableWithContext"] += int(bool(experiment.get("sent")))
        counts["baselineComplete"] += int(base_ok)
        counts["experimentComplete"] += int(exp_ok)
        counts["gained"] += int(gained)
        counts["lost"] += int(lost)
        counts["feedbackFired"] += int(feedback_fired)
        counts["feedbackHit"] += int(feedback_hit)

        if isinstance(s.get("touched"), bool):
            key = "touched" if s["touched"] else "untouched"
            bucket = touched_buckets.setdefault(key, _new_bucket())
            _update_bucket(bucket, answerable, base_ok, exp_ok, gained, lost,
                           feedback_fired, feedback_hit, base_m, exp_m)
        if isinstance(s.get("tag"), str) and s["tag"]:
            bucket = tag_buckets.setdefault(s["tag"], _new_bucket())
            _update_bucket(bucket, answerable, base_ok, exp_ok, gained, lost,
                           feedback_fired, feedback_hit, base_m, exp_m)

        should_propose = propose and before == "recall" and s.get("repair")
        if (should_propose or compare_rescue) and groups and s.get("rescueQuery"):
            rescue = replay(root, dict(base, queries=[s["rescueQuery"]], kinds=[]))
            group = first_complete(groups, lambda r: in_prompt(r, rescue))
            if compare_rescue:
                report["rescue"] = stage_of_loss(rescue, groups)
                counts["rescueQueries"] += 1
                counts["rescueComplete"] += int(bool(group))
            proposal = repair_from_sources(s, group) if group and should_propose else None
            if proposal:
                report["proposalId"] = request(root, "/proposals", proposal)
                counts["proposed"] += 1
        if emit_per_sample:
            print(json.dumps(report, ensure_ascii=False))

    summary = dict(counts)
    if qrels_baseline:
        n = len(qrels_baseline)
        summary["qrelsQueries"] = n
        summary["baselineNdcg10"] = round(sum(m["ndcg10"] for m in qrels_baseline) / n, 6)
        summary["experimentNdcg10"] = round(sum(m["ndcg10"] for m in qrels_experiment) / n, 6)
        summary["baselineRecall30"] = round(sum(m["recall30"] for m in qrels_baseline) / n, 6)
        summary["experimentRecall30"] = round(sum(m["recall30"] for m in qrels_experiment) / n, 6)
        summary["baselineHit5"] = round(sum(m["hit5"] for m in qrels_baseline) / n, 6)
        summary["experimentHit5"] = round(sum(m["hit5"] for m in qrels_experiment) / n, 6)
    if touched_buckets:
        summary["byTouched"] = {k: _finalize_bucket(v) for k, v in touched_buckets.items()}
    if tag_buckets:
        summary["byTag"] = {k: _finalize_bucket(v) for k, v in tag_buckets.items()}
    for name, values in latency.items():
        if values:
            summary[name + "ReplayP50Ms"] = percentile_ms(values, 0.50)
            summary[name + "ReplayP95Ms"] = percentile_ms(values, 0.95)
    return summary


def learn(api, samples, regression_file, eval_samples=None, checkpoints=None,
          eval_kinds=None, candidate_budget=None, top_k=None, doc_map=None):
    with open(regression_file, encoding="utf-8") as stream:
        regression_set = [json.loads(line) for line in stream if line.strip()]
    if any(s.get("split") != "regression" for s in regression_set):
        raise ValueError("regression input must contain only regression samples")

    status_counts = Counter({status: 0 for status in LEARN_STATUSES})
    latencies = []
    checkpoints_out = []
    checkpoint_set = set(checkpoints or ())
    if eval_samples is not None and not checkpoint_set:
        checkpoint_set = {0, len(samples)}
    active_eval_kinds = list(eval_kinds) if eval_kinds else ["question"]

    def run_checkpoint(step):
        eval_summary = evaluate(
            api,
            eval_samples,
            active_eval_kinds,
            candidate_budget=candidate_budget,
            top_k=top_k,
            doc_map=doc_map,
            emit_per_sample=False,
        )
        entry = {
            "type": "checkpoint",
            "checkpoint": step,
            "publishedSoFar": status_counts["published"],
            "eval": eval_summary,
        }
        checkpoints_out.append(entry)
        print(json.dumps(entry, ensure_ascii=False), file=sys.stderr, flush=True)

    if eval_samples is not None and 0 in checkpoint_set:
        run_checkpoint(0)

    for idx, sample in enumerate(samples, 1):
        question = sample["question"]
        questions = list(dict.fromkeys(r["question"] for r in regression_set
                                       if r["kb"] == sample["kb"]
                                       and r["question"].strip().casefold() != question.strip().casefold()))[:3]
        if not questions:
            raise ValueError(f"No regression questions for knowledge base {sample['kb']}")
        root = api.rstrip("/") + "/rag/retrieval-feedback/" + quote(sample["kb"], safe="")
        started = time.monotonic()
        outcome = request(root, "/learn", {"sampleId": sample["id"], "question": question,
                                           "regressionQueries": questions})
        latency_ms = round(1000 * (time.monotonic() - started))
        latencies.append(latency_ms)
        status = outcome.get("status") or "unknown"
        status_counts[status] += 1
        print(
            json.dumps(
                dict(outcome, id=sample["id"], regressionQueries=questions, latencyMs=latency_ms),
                ensure_ascii=False,
            ),
            flush=True,
        )
        if eval_samples is not None and idx in checkpoint_set:
            run_checkpoint(idx)

    summary = {
        "samples": len(samples),
        "statusCounts": dict(status_counts),
        "learnP50Ms": percentile_ms(latencies, 0.50),
        "learnP95Ms": percentile_ms(latencies, 0.95),
    }
    if eval_samples is not None:
        summary["checkpoints"] = checkpoints_out
    print(json.dumps(summary, ensure_ascii=False), file=sys.stderr, flush=True)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", help="labelled JSONL; source offsets are Unicode code points")
    parser.add_argument("--api", required=True, help="API root including /api/documind")
    parser.add_argument("--kinds", nargs="*", choices=["question", "interval", "wiki"], default=[])
    parser.add_argument("--candidate-budget", type=int, help="same fused-candidate cap in both runs")
    parser.add_argument("--top-k", type=int, help="override per-sample topK")
    parser.add_argument("--doc-map", help="optional JSON file mapping DocuMind docId to external corpus ID")
    parser.add_argument("--draft", help="evaluate one unpublished patch")
    parser.add_argument("--compare-rescue", action="store_true", help="also replay the baseline with the supplied rescue query")
    parser.add_argument("--learn", action="store_true", help="learn and publish from unlabelled adaptation queries")
    parser.add_argument("--regressions", help="separate JSONL of stable regression questions for --learn")
    parser.add_argument("--eval-dataset", help="optional held-out JSONL evaluated at --checkpoints during --learn")
    parser.add_argument("--checkpoints", nargs="*", type=int, help="1-based sample counts (plus optional 0) to run --eval-dataset during --learn")
    parser.add_argument("--propose", action="store_true", help="create drafts from reviewed adaptation samples")
    args = parser.parse_args()
    with open(args.dataset, encoding="utf-8") as stream:
        samples = [json.loads(line) for line in stream if line.strip()]
    doc_map = None
    if args.doc_map:
        with open(args.doc_map, encoding="utf-8") as stream:
            doc_map = json.load(stream)
    if (args.propose or args.learn) and any(s.get("split") != "adapt" for s in samples):
        parser.error("adaptation input must contain only adapt samples")
    if args.learn:
        if args.propose or not args.regressions:
            parser.error("--learn requires --regressions and runs separately from --propose")
        eval_samples = None
        if args.eval_dataset:
            with open(args.eval_dataset, encoding="utf-8") as stream:
                eval_samples = [json.loads(line) for line in stream if line.strip()]
        elif args.checkpoints:
            parser.error("--checkpoints requires --eval-dataset")
        learn(
            args.api,
            samples,
            args.regressions,
            eval_samples=eval_samples,
            checkpoints=args.checkpoints,
            eval_kinds=args.kinds,
            candidate_budget=args.candidate_budget,
            top_k=args.top_k,
            doc_map=doc_map,
        )
        return
    summary = evaluate(
        args.api,
        samples,
        args.kinds,
        draft=args.draft,
        candidate_budget=args.candidate_budget,
        top_k=args.top_k,
        compare_rescue=args.compare_rescue,
        propose=args.propose,
        doc_map=doc_map,
    )
    print(json.dumps(summary, ensure_ascii=False), file=sys.stderr)


if __name__ == "__main__":
    main()
