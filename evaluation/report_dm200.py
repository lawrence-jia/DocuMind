"""Aggregate only complete, validated per-answer results. Never impute missing grades."""
import argparse
import csv
from collections import Counter, defaultdict
import hashlib
import io
import json
import math
import os
from pathlib import Path
import random
from statistics import mean

from judge_dm200 import MODEL_NAMES, PARAMS, PROMPT, key, payload, validate
from measure_dm200 import WIDTH, citation_indices
from prepare_dm200 import HERE
from prepare_judge import MODE_NAMES, digest, lines, require, write


def unique(name, out):
    data = list(lines(out / f"{name}.jsonl"))
    lookup = {key(row): row for row in data}
    require(len(data) == len(lookup), f"Duplicate rows in {name}")
    return lookup


def load(base):
    out = base / "judged"
    require((out / "manifest.json").is_file(), f"Missing frozen run: {out}")
    cfg = json.loads((out / "rubric.json").read_text())
    manifest = json.loads((out / "manifest.json").read_text())
    require(cfg["inputs"] == manifest["cases_sha256"] == digest(out / "cases.jsonl"), "Inputs changed")
    require(cfg["params"] == PARAMS and cfg["prompt"] == PROMPT, "Rubric changed")
    audit = manifest["systems"]["documind"]
    mode = audit.get("mode") or json.loads((base / "config.json").read_text())["execution"]["mode"]
    require(mode in MODE_NAMES, "Unexpected chat mode")
    for name in ("predictions", "traces"):
        require(digest(base / f"{name}.jsonl") == audit[f"{name}_sha256"], f"Changed {name}")
    if "retrieval_sha256" in manifest:
        require(digest(out / "retrieval.jsonl") == manifest["retrieval_sha256"], "Changed retrieval")
    cases, ret, grades = (unique(x, out) for x in ("cases", "retrieval", "grades"))
    expected = {(qid, "documind") for qid in range(1, 201)}
    require(cases.keys() == ret.keys() == grades.keys() == expected, f"Incomplete or mismatched results in {out}")
    rows = []
    for k, c in sorted(cases.items()):
        r, g = ret[k], grades[k]
        req = payload(c, retry=g.get("max_tokens", 2048) == 8192)
        digest_req = hashlib.sha256(json.dumps(req, ensure_ascii=False).encode()).hexdigest()
        require(digest_req == g["request_hash"] and g["model"] in MODEL_NAMES, f"Bad provenance {k}")
        grade = validate(g, c)
        answerable = bool(c["gold"])
        correct = grade["correct"] == "full"
        supported = grade["support"] == "full" and grade["mode"] != "abstain"
        row = {**r, **grade, "judge": g["model"], "evidence": c["evidence"],
               "source": c["source"], "kind": c["kind"], "gold": c["gold"],
               "group": "single" if len(c["gold"]) == 1 else "multi" if answerable else "null",
               "correct_full": correct, "supported_full": supported, "grounded": correct and supported,
               "first_s": c["first_ms"] / 1000, "total_s": c["total_ms"] / 1000,
               "restored": sum(e["restored"] for e in c["evidence"]),
               "restored_cited": any(c["evidence"][i-1]["restored"] for i in grade["ids"]),
               "question": c["question"], "reference": c["reference"], "answer": c["answer"]}
        rows.append(row)
    usage = {k: sum((g.get("usage") or {}).get(k, 0) for g in grades.values())
             for k in ("prompt_tokens", "completion_tokens")}
    usage["missing"] = sum(not g.get("usage") for g in grades.values())
    usage["long_retry"] = sum(g.get("max_tokens", 2048) > 2048 for g in grades.values())
    stats = summarize(rows, audit)
    stats.update(run_id=audit["run"], chat_mode=mode, judge_usage=usage,
                 seconds=timings(list(lines(base / "predictions.jsonl"))),
                 csv_timing=manifest.get("timing_source", "client"),
                 grounded_hits=sum(r["grounded"] for r in rows if r["gold"]))
    if all("cited" in r for r in rows):
        stats["fully_cited"] = sum(bool(r["gold"]) and r["cited"] == r["gold"] for r in rows)
    if all("trace" in r for r in rows):
        stats["followup"] = followup(rows)
    return rows, stats, manifest["hashes"]


def quantile(values, p):
    return sorted(values)[math.ceil(p * len(values)) - 1]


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


def quality(rows):
    out = {k: mean(r[k] for r in rows) for k in (
        "recall5", "complete5", "mrr5", "coverage", "correct_full", "supported_full", "grounded", "blocks", "chars")}
    out.update(n=len(rows), gold_links=sum(len(r["gold"]) for r in rows),
               covered_links=sum(len(r["covered"]) for r in rows),
               observed_coverage=mean(len(r["observed_only"]) / len(r["gold"]) for r in rows),
               restored_cited=sum(r["restored_cited"] for r in rows),
               correct_counts=dict(Counter(r["correct"] for r in rows)),
               incomplete_support=sum(r["correct_full"] and not r["supported_full"] for r in rows),
               full_evidence_wrong=sum(r["gold"] == r["covered"] and not r["correct_full"] for r in rows))
    return out


def summarize(rows, audit):
    pos = [r for r in rows if r["gold"]]
    neg = [r for r in rows if not r["gold"]]
    require((len(pos), len(neg)) == (180, 20), "Unexpected denominator")
    groups = {"all": quality(pos)}
    for tag in ["single", "multi", "crud", "enterprise", "musique", "multihop"]:
        groups[tag] = quality([r for r in pos if tag in (r["source"], r["group"])])
    neg_stats = {m: [r["qid"] for r in neg if r["mode"] == m] for m in ("abstain", "disclosed", "assert")}
    neg_stats["unsupported_assert"] = [r["qid"] for r in neg if r["mode"] == "assert" and not r["supported_full"]]
    neg_stats["review"] = [r["qid"] for r in neg if r["bad_citation"] or r["supported_full"]]
    perf = {k: [quantile([r[k] for r in rows], p) for p in (.5, .95)] for k in ("first_s", "total_s")}
    perf.update(attempts=audit["attempts"], failed_qids=audit["failed_qids"], eventual=len(rows))
    return dict(quality=groups, unanswerable=neg_stats, timing=perf,
                citation_flags=[r["qid"] for r in rows if r["bad_citation"]])


def paired(rows, opponent, reps=10000):
    # Bootstrap the paired differences by question, keeping the single/multi mix fixed.
    pairs = {(r["qid"], r["system"]): r for r in rows if r["gold"]}
    strata = defaultdict(list)
    for (qid, s), a in pairs.items():
        if s == "documind":
            b = pairs[qid, opponent]
            strata[a["group"]].append(int(a["grounded"]) - int(b["grounded"]))
    diff = [d for v in strata.values() for d in v]
    rng = random.Random(42)
    draws = [sum(sum(rng.choices(v, k=len(v))) for v in strata.values()) / len(diff) for _ in range(reps)]
    return dict(delta=mean(diff), ci95=[quantile(draws, .025), quantile(draws, .975)],
                wins=diff.count(1), ties=diff.count(0), losses=diff.count(-1))


def followup(dm):
    fired = [r for r in dm if r["trace"]["followup"]]
    valid = [r for r in fired if r["gold"] and all(r["trace"][k] is not None for k in ("before", "after"))]
    def change(a, b):
        return [r["qid"] for r in valid if (r["trace"]["before"] == r["gold"]) == a
                and (r["trace"]["after"] == r["gold"]) == b]
    if not valid:
        return dict(fired=len(fired), answerable=sum(bool(r["gold"]) for r in fired), valid=0,
                    before=0, after=0, gained=[], lost=[], dropped_pid=[],
                    stops=dict(Counter(r["trace"]["stop"] for r in dm)))
    return dict(fired=len(fired), answerable=sum(bool(r["gold"]) for r in fired), valid=len(valid),
                before=mean(len(r["trace"]["before"]) / len(r["gold"]) for r in valid),
                after=mean(len(r["trace"]["after"]) / len(r["gold"]) for r in valid),
                gained=change(False, True), lost=change(True, False),
                dropped_pid=[r["qid"] for r in valid if set(r["trace"]["before"]) - set(r["trace"]["after"])],
                stops=dict(Counter(r["trace"]["stop"] for r in dm)))


def save_csv(path, rows):
    stream = io.StringIO(newline="")
    cols = ["qid", "system", "chat_mode_name", "judge", "source", "group", "kind", "correct", "support", "mode", "bad_citation",
            "grounded", "reason", "ids", "recall5", "complete5", "mrr5", "coverage", "gold", "top5",
            "covered", "observed_only", "restored", "restored_cited", "blocks", "chars",
            "first_s", "total_s", "question", "reference", "answer"]
    if rows and "cited" in rows[0]:
        cols.append("cited")
    writer = csv.DictWriter(stream, fieldnames=cols)
    writer.writeheader()
    for r in rows:
        item = {k: r.get(k, "") for k in cols}
        if not r["gold"]:
            item["grounded"] = ""
        for k, v in item.items():
            if isinstance(v, str) and v.lstrip().startswith(("=", "+", "-", "@")):
                item[k] = "'" + v
        writer.writerow(item)
    write(path, "\ufeff" + stream.getvalue())


def review_page(rows, names):
    index = {}
    for r in rows:
        q = index.setdefault(r["qid"], {k: r[k] for k in ("question", "reference", "source", "kind", "group")})
        blocks = r["evidence"]
        part = {k: r[k] for k in ("correct", "support", "grounded", "mode", "bad_citation",
                                   "answer", "reason", "total_s", "blocks")}
        part.update(name=names[r["system"]], judge=r["judge"].split("/")[-1],
                    citations=sorted(citation_indices(r["answer"])), assessed=r["ids"],
                    refs=[{**e, "index": i} for i, e in enumerate(blocks, 1)])
        q.setdefault("rows", []).append(part)
    content = json.dumps(index, ensure_ascii=False).replace("<", "\\u003c")
    return (HERE / "review_template.html").read_text().replace("__DATA__", content)


def report(methods, names, pairs):
    clock = "服务端" if methods["documind"]["csv_timing"] == "server" else "客户端"
    title = "DM200 测评对比" if pairs else names["documind"]
    md = [f"# {title}", "",
          "每轮 180 道可回答题和 20 道无答案题，回答质量分母含拒答。", "",
          "## 回答质量", "",
          "主指标为有据正确率。只有回答完整正确，且全部关键事实与必要推理都能由该系统留存的证据支持，才记 1 分。"
          "答对但依据不足、仅部分答对、拒答都记 0 分。", "",
          "| 系统 | 完整正确 | 充分有据 | 有据正确 | 答对但依据不足 |",
          "|---|---:|---:|---:|---:|"]
    def rate(g, key):
        return f"{round(g[key]*g['n'])}/{g['n']}（{g[key]:.2%}）"
    for s, name in names.items():
        g = methods[s]["quality"]["all"]
        md.append(f"| {name} | {rate(g,'correct_full')} | {rate(g,'supported_full')} | {rate(g,'grounded')} | {g['incomplete_support']} |")
    if pairs:
        md += ["", "### 有据正确率的同题差值", "",
               f"| {names['documind']} 相对各轮 | 差值（百分点） | 95% 重采样区间（百分点） | 胜 / 平 / 负 |",
               "|---|---:|---:|---:|"]
        for s, v in pairs.items():
            lo, hi = v["ci95"]
            md.append(f"| {names[s]} | {100*v['delta']:+.2f} | {100*lo:+.2f} 至 {100*hi:+.2f} | {v['wins']} / {v['ties']} / {v['losses']} |")
        md += ["", "按单证据和多证据题分层，有放回地抽取 10,000 组配对样本。区间仅反映题目抽样差异，不含裁判波动。若区间包含 0，无法据此确认领先。"]
    md += ["", "### 各组有据正确率", "", "| 组别 | " + " | ".join(names.values()) + " |", "|---|" + "---:|" * len(names)]
    for group, title in [("single", "单证据"), ("multi", "多证据"), ("enterprise", "Enterprise"),
                         ("crud", "CRUD"), ("musique", "MuSiQue"), ("multihop", "MultiHop-RAG")]:
        md.append(f"| {title} | " + " | ".join(rate(methods[s]["quality"][group], "grounded") for s in names) + " |")
    md += ["", "## 无答案题", "",
           "前三类互斥，每行合计 20。明确说明缺少库内依据后仍给出具体答案，归为披露补充。"
           "末列为未披露且缺少充分证据的断言，是风险指标，不能据此断言内容在现实中必然为假。", "",
           "| 系统 | 拒答 | 披露补充 | 直接回答 | 未披露且依据不足 |", "|---|---:|---:|---:|---:|"]
    for s, name in names.items():
        neg = methods[s]["unanswerable"]
        md.append(f"| {name} | " + " | ".join(f"{len(neg[k])}/20" for k in ("abstain","disclosed","assert","unsupported_assert")) + " |")
    md += ["", "## 证据检索", "",
           f"仅当片段中有连续 {WIDTH} 个规范化字符在对应上传文件内唯一且属于标准段落正文，才计命中。忽略段落标题。"
           "按题等权，前五条取原始顺序。完整命中要求同一道题的全部标注段落都命中。", "",
           "| 系统 | Recall@5 | MRR@5 | 完整命中@5 | 全部可见证据覆盖 | 命中标注数 | 平均证据条数 / 字符 |",
           "|---|---:|---:|---:|---:|---:|---:|"]
    for s, name in names.items():
        g = methods[s]["quality"]["all"]
        md.append(f"| {name} | {g['recall5']:.2%} | {g['mrr5']:.4f} | {g['complete5']:.2%} | {g['coverage']:.2%} | {g['covered_links']}/{g['gold_links']} | {g['blocks']:.1f} / {g['chars']:,.0f} |")
    md += ["", "各轮按 DocuMind 留存的来源顺序统计。证据预算和截断策略会影响覆盖率。", ""]
    for s, name in names.items():
        if "followup" in methods[s]:
            f = methods[s]["followup"]
            md += [f"## {name} 按需补查", "",
                   f"共 {f['fired']}/200 题执行补查，其中 {f['answerable']} 道可回答，{f['valid']} 道可比较。"
                   f"按实际选中分块与原文位置的重叠计算，补查前覆盖 {f['before']:.2%}，补查后 {f['after']:.2%}。"
                   f"{len(f['gained'])} 题由不全变完整，{len(f['lost'])} 题由完整变不全，{len(f['dropped_pid'])} 题丢失过原有标注。", ""]
    md += ["## 可靠性与耗时", "",
           "| 系统 | 原始请求成功 | 补跑后完整 | 首字 P50 / P95（秒） | 完整 P50 / P95（秒） |",
           "|---|---:|---:|---:|---:|"]
    for s, name in names.items():
        p = methods[s]["timing"]
        first, total = p["first_s"], p["total_s"]
        md.append(f"| {name} | {p['eventual']}/{p['attempts']} | {p['eventual']}/200 | {first[0]:.2f} / {first[1]:.2f} | {total[0]:.2f} / {total[1]:.2f} |")
    md += ["", f"耗时取每题最终成功请求的{clock}记录，采用最近秩分位数。原始请求包含失败尝试，请核对各轮并发条件。", "",
           "## 复核", "",
           "裁判只收到单条问题、参考答案、回答和编号证据，没有提供系统名。回答格式仍可能暴露来源。"
           "每条只采纳一个有效判分，模型可能对推断、术语、部分回答及引用关系作出不同判断。"
           "引用告警单独复核，不直接当成已确认的虚假引用。", "",
           "[逐题对照页](review.html) · [逐题明细](results.csv) · [复核清单](review.csv) · [统计结果](summary.json)"]
    md.insert(-1, "引用告警题号见下表，供检查原文与证据。")
    md[-1:-1] = ["", "| 系统 | 引用告警题号 |", "|---|---|"] + [
        f"| {name} | " + ("、".join("Q" + str(q) for q in methods[s]["citation_flags"]) or "无") + " |"
        for s, name in names.items()] + [""]
    return "\n".join(md) + "\n"


def generate(base, compare_with=()):
    """Compare already graded runs without submitting any answers for grading."""
    runs = [base.resolve(), *(p.resolve() for p in compare_with)]
    require(len(set(runs)) == len(runs), "Run directories must be distinct")
    names, methods, rows = {}, {}, []
    for i, run in enumerate(runs):
        system = f"baseline_{i}" if i else "documind"
        group, stats, hashes = load(run)
        if i == 0:
            reference = hashes
        require(hashes == reference, "Different datasets")
        require(not i or stats["csv_timing"] == methods["documind"]["csv_timing"], "Different timing sources")
        names[system] = MODE_NAMES[stats["chat_mode"]]
        stats["chat_mode_name"] = names[system]
        methods[system] = stats
        for row in group:
            row["system"] = system
            row["chat_mode_name"] = names[system]
        rows.extend(group)
    counts = Counter(names.values())
    for i, (system, name) in enumerate(names.items(), 1):
        if counts[name] > 1:
            names[system] = f"{name}（第 {i} 轮）"
    pairs = {s: paired(rows, s) for s in methods if s != "documind"}
    out = base / "comparison" if pairs else base
    summary = dict(names=names, systems=methods, paired=pairs) if pairs else methods["documind"]
    out.mkdir(exist_ok=True)
    write(out / "review.html", review_page(rows, names))
    save_csv(out / "results.csv", rows)
    save_csv(out / "review.csv", [r for r in rows if not r["gold"] or r["bad_citation"] or
                                 r["correct_full"] != r["supported_full"] or r["restored_cited"]])
    write(out / "summary.json", json.dumps(summary, ensure_ascii=False, indent=2) + "\n")
    write(out / "report.md", report(methods, names, pairs))
    print(out / "report.md")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="Run directory containing judged/")
    parser.add_argument("--compare-with", type=Path, nargs="+", default=[], help="Other graded run directories")
    args = parser.parse_args()
    os.umask(0o077)
    generate(args.out, args.compare_with)
