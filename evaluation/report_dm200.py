"""Aggregate only complete, validated per-answer results. Never impute missing grades."""
import csv
from collections import Counter, defaultdict
import hashlib
import io
import json
import math
import random
from statistics import mean

from prepare_judge import HERE, OUT, RUNS, digest, lines, require, write
from judge_dm200 import MODEL, PARAMS, PROMPT, key, payload, validate
from measure_dm200 import WIDTH

NAMES = {"documind": "DocuMind", "quick": "WeKnora 快速", "smart": "WeKnora 智能"}


def unique(name, out=OUT):
    data = list(lines(out / f"{name}.jsonl"))
    lookup = {key(row): row for row in data}
    require(len(data) == len(lookup), f"Duplicate rows in {name}")
    return lookup


def load(out=OUT, expected=600):
    cfg = json.loads((out / "rubric.json").read_text())
    manifest = json.loads((out / "manifest.json").read_text())
    require(cfg["inputs"] == manifest["cases_sha256"] == digest(out / "cases.jsonl"), "Inputs changed")
    require(cfg["params"] == PARAMS and cfg["prompt"] == PROMPT, "Rubric changed")
    cases, ret, grades = (unique(x, out) for x in ("cases", "retrieval", "grades"))
    require(len(cases) == expected and cases.keys() == ret.keys() == grades.keys(),
            f"Incomplete comparison: {len(grades)}/{expected} results, missing {sorted(cases.keys()-grades.keys())[:8]}")
    previous = out / "minimax/grades.jsonl"
    original = unique("minimax/grades", out) if previous.exists() else {}
    if original:
        prior = json.loads((previous.parent / "rubric.json").read_text())
        require(prior["inputs"] == cfg["inputs"] and prior["prompt"] == cfg["prompt"], "Different judge criteria")
        require(all(grades.get(k) == grade for k, grade in original.items()), "Frozen MiniMax grades changed")
    rows = []
    for k, c in sorted(cases.items()):
        r, g = ret[k], grades[k]
        req = payload(c, retry=g.get("max_tokens", 2048) == 8192)
        model = MODEL
        if k in original:
            model = prior["params"]["model"]
            req["model"] = model
        digest_req = hashlib.sha256(json.dumps(req, ensure_ascii=False).encode()).hexdigest()
        require(digest_req == g["request_hash"] and g["model"] == model, f"Bad provenance {k}")
        grade = validate(g, c)
        answerable = bool(c["gold"])
        correct = grade["correct"] == "full"
        supported = grade["support"] == "full" and grade["mode"] != "abstain"
        row = {**r, **grade, "judge": model, "source": c["source"], "kind": c["kind"], "gold": c["gold"],
               "group": "single" if len(c["gold"]) == 1 else "multi" if answerable else "null",
               "correct_full": correct, "supported_full": supported, "grounded": correct and supported,
               "first_s": c["first_ms"] / 1000, "total_s": c["total_ms"] / 1000,
               "restored": sum(e["restored"] for e in c["evidence"]),
               "restored_cited": any(c["evidence"][i-1]["restored"] for i in grade["ids"]),
               "question": c["question"], "reference": c["reference"], "answer": c["answer"]}
        rows.append(row)
    usage = {k: sum(g["usage"][k] for g in grades.values()) for k in ("prompt_tokens", "completion_tokens")}
    usage["long_retry"] = sum(g.get("max_tokens", 2048) > 2048 for g in grades.values())
    return rows, manifest, usage


def quantile(values, p):
    return sorted(values)[math.ceil(p * len(values)) - 1]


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


def followup(rows):
    dm = [r for r in rows if r["system"] == "documind"]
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
    cols = ["qid", "system", "judge", "source", "group", "kind", "correct", "support", "mode", "bad_citation",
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
    write(OUT / path, "\ufeff" + stream.getvalue())


def judge_mix(rows):
    voters = defaultdict(set)
    for r in rows:
        voters[r["qid"]].add(r["judge"])
    same = {q for q, judges in voters.items() if len(judges) == 1}
    detail = {}
    for s in RUNS:
        group = [r for r in rows if r["system"] == s]
        matched = [r for r in group if r["qid"] in same and r["gold"]]
        detail[s] = dict(judges=dict(Counter(r["judge"] for r in group)),
                         same_judge_n=len(matched), same_judge_hits=sum(r["grounded"] for r in matched))
    return dict(same_judge_qids=sorted(same), mix=detail)


def review_page(rows, out=OUT, names=NAMES):
    cases = unique("cases", out)
    index = {}
    for r in rows:
        q = index.setdefault(r["qid"], {k: r[k] for k in ("question", "reference", "source", "kind", "group")})
        case = cases[key(r)]
        blocks = case["evidence"]
        part = {k: r[k] for k in ("correct", "support", "grounded", "mode", "bad_citation",
                                   "answer", "reason", "total_s", "blocks")}
        indices = range(1, len(blocks) + 1) if "refs" in case else dict.fromkeys(r["ids"])
        part.update(name=names[r["system"]], judge=r["judge"].split("/")[-1],
                    refs=[{**blocks[i-1], "index": i} for i in indices])
        if "refs" in case:
            part.update(citations=case["refs"], assessed=r["ids"])
        q.setdefault("rows", []).append(part)
    content = json.dumps(index, ensure_ascii=False).replace("<", "\\u003c")
    return (HERE / "review_template.html").read_text().replace("__DATA__", content)


def report(summary):
    methods = summary["systems"]
    md = ["# DM200 三组同题评价", "",
          "每组 180 道可回答题和 20 道无答案题，回答质量分母含拒答。"
          "三组复用冻结回答。检索、性能和 Agent 补查指标从原始记录重新计算。", "",
          "## 回答质量", "",
          "主指标为有据正确率。只有回答完整正确，且全部关键事实与必要推理都能由该系统留存的证据支持，才记 1 分。"
          "答对但依据不足、仅部分答对、拒答都记 0 分。", "",
          "| 系统 | 完整正确 | 充分有据 | 有据正确 | 答对但依据不足 |",
          "|---|---:|---:|---:|---:|"]
    def rate(g, key):
        return f"{round(g[key]*g['n'])}/{g['n']}（{g[key]:.2%}）"
    for s, name in NAMES.items():
        g = methods[s]["quality"]["all"]
        md.append(f"| {name} | {rate(g,'correct_full')} | {rate(g,'supported_full')} | {rate(g,'grounded')} | {g['incomplete_support']} |")
    md += ["", "### 裁判构成与同裁判复核", "",
           "每条回答只采纳一份有效评分。切换前的 MiniMax M4 结果原样保留，DeepSeek V4.1 Flash 补齐缺项。"
           "两者采用相同评分规则。各组裁判占比不同，DeepSeek 还与生成模型同系列，可能引入自评偏差。"
           "末列仅取同题三个回答都由同一裁判评价的可回答题，属于子集复核。", "",
           "| 系统 | MiniMax M4 | DeepSeek V4.1 Flash | 同裁判子集有据正确 |",
           "|---|---:|---:|---:|"]
    for s, name in NAMES.items():
        v = summary["judges"]["mix"][s]
        counts = v["judges"]
        n, hits = v["same_judge_n"], v["same_judge_hits"]
        rate_text = f"{hits}/{n}（{hits/n:.2%}）" if n else "无"
        md.append(f"| {name} | {counts.get('workbuddy/minimax-m4',0)} | {counts.get(MODEL,0)} | {rate_text} |")
    md += ["", "### 有据正确率的同题差值", "",
           "| DocuMind 对比 | 差值（百分点） | 95% 重采样区间（百分点） | 胜 / 平 / 负 |",
           "|---|---:|---:|---:|"]
    for s, v in summary["paired"].items():
        lo, hi = v["ci95"]
        md.append(f"| {NAMES[s]} | {100*v['delta']:+.2f} | {100*lo:+.2f} 至 {100*hi:+.2f} | {v['wins']} / {v['ties']} / {v['losses']} |")
    md += ["", "按单证据和多证据题分层，有放回地抽取 10,000 组配对样本。区间仅反映题目抽样差异，不含裁判波动。若区间包含 0，无法据此确认领先。", "",
           "### 各组有据正确率", "", "| 组别 | DocuMind | WeKnora 快速 | WeKnora 智能 |", "|---|---:|---:|---:|"]
    for group, title in [("single", "单证据"), ("multi", "多证据"), ("enterprise", "Enterprise"),
                         ("crud", "CRUD"), ("musique", "MuSiQue"), ("multihop", "MultiHop-RAG")]:
        md.append(f"| {title} | " + " | ".join(rate(methods[s]["quality"][group], "grounded") for s in NAMES) + " |")
    doc = methods["documind"]["quality"]["enterprise"]
    smart = methods["smart"]["quality"]["enterprise"]
    if doc["grounded"] < smart["grounded"]:
        md += ["", f"企业题中，DocuMind 达到有据正确标准的题目比智能推理少 {round(smart['grounded']*smart['n'] - doc['grounded']*doc['n'])} 道。"
               f"DocuMind 有 {doc['incomplete_support']} 题答对但依据不足。建议先对照这些题的回答与实际引用，检查遗漏条款和没有材料支持的补充。"]
    md += ["", "## 无答案题", "",
           "前三类互斥，每行合计 20。明确说明缺少库内依据后仍给出具体答案，归为披露补充。"
           "末列为未披露且缺少充分证据的断言，是风险指标，不能据此断言内容在现实中必然为假。", "",
           "| 系统 | 拒答 | 披露补充 | 直接回答 | 未披露且依据不足 |", "|---|---:|---:|---:|---:|"]
    for s, name in NAMES.items():
        neg = methods[s]["unanswerable"]
        md.append(f"| {name} | " + " | ".join(f"{len(neg[k])}/20" for k in ("abstain","disclosed","assert","unsupported_assert")) + " |")
    md += ["", "## 证据检索", "",
           f"仅当片段中有连续 {WIDTH} 个规范化字符在对应上传文件内唯一且属于标准段落正文，才计命中。忽略段落标题。"
           "按题等权，前五条取原始顺序。完整命中要求同一道题的全部标注段落都命中。", "",
           "| 系统 | Recall@5 | MRR@5 | 完整命中@5 | 全部可见证据覆盖 | 命中标注数 | 平均证据条数 / 字符 |",
           "|---|---:|---:|---:|---:|---:|---:|"]
    for s, name in NAMES.items():
        g = methods[s]["quality"]["all"]
        md.append(f"| {name} | {g['recall5']:.2%} | {g['mrr5']:.4f} | {g['complete5']:.2%} | {g['coverage']:.2%} | {g['covered_links']}/{g['gold_links']} | {g['blocks']:.1f} / {g['chars']:,.0f} |")
    sg = methods["smart"]["quality"]["all"]
    md += ["", "DocuMind 取实际发给模型的引用，快速问答取返回的知识引用，智能推理取所有工具结果按首次出现顺序去重。"
           "智能模式的工具并集可能超过最终可见上下文。三种证据预算和顺序不同，以上指标用于诊断，不作为统一排名。", "",
           f"智能模式有 {summary['restored_questions']} 题、{summary['restored_slots']} 个证据位置由原知识库 ID 还原。"
           f"排除还原正文时，可回答题的覆盖为 {sg['observed_coverage']:.2%}。"
           f"裁判的支持证据编号在 {sg['restored_cited']} 道可回答题中涉及还原正文。", ""]
    f = summary["followup"]
    md += ["## DocuMind 按需补查", "",
           f"共 {f['fired']}/200 题执行补查，其中 {f['answerable']} 道可回答，{f['valid']} 道可比较。"
           f"按实际选中分块与原文位置的重叠计算，补查前覆盖 {f['before']:.2%}，补查后 {f['after']:.2%}。"
           f"{len(f['gained'])} 题由不全变完整，{len(f['lost'])} 题由完整变不全，{len(f['dropped_pid'])} 题丢失过原有标注。"
           "这是同一链路中的变化，包含选段和排序的影响。", "",
           "## 可靠性与耗时", "",
           "| 系统 | 原始请求成功 | 补跑后完整 | 首字 P50 / P95（秒） | 完整 P50 / P95（秒） |",
           "|---|---:|---:|---:|---:|"]
    for s, name in NAMES.items():
        p = methods[s]["timing"]
        first, total = p["first_s"], p["total_s"]
        md.append(f"| {name} | {p['eventual']}/{p['attempts']} | {p['eventual']}/200 | {first[0]:.2f} / {first[1]:.2f} | {total[0]:.2f} / {total[1]:.2f} |")
    md += ["", "耗时取每题最终成功请求的客户端记录，采用最近秩分位数。原始请求包含失败尝试，各组运行时间和并发不同。", "",
           "## 复核", "",
           "裁判只收到单条问题、参考答案、回答和编号证据，没有提供系统名。回答格式仍可能暴露来源。"
           "每条只采纳一个有效判分，模型可能对推断、术语、部分回答及引用关系作出不同判断。"
           "引用告警单独复核，不直接当成已确认的虚假引用。", "",
           "[逐题对照页](review.html) · [逐题明细](answers.csv) · [复核清单](review.csv) · [统计结果](summary.json) · [裁判规则](rubric.json) · [输入清单](manifest.json)"]
    md.insert(-1, "引用告警题号见下表，供检查原文与证据。")
    md[-1:-1] = ["", "| 系统 | 引用告警题号 |", "|---|---|"] + [
        f"| {name} | " + ("、".join("Q" + str(q) for q in methods[s]["citation_flags"]) or "无") + " |"
        for s, name in NAMES.items()] + [""]
    return "\n".join(md) + "\n"


def main():
    rows, manifest, usage = load()
    metrics = {"judges": judge_mix(rows), "valid_grade_usage": usage, "restored_questions": len(manifest["restored_questions"]),
               "restored_slots": manifest["restored_slots"], "systems": {}, "followup": followup(rows),
               "paired": {s: paired(rows, s) for s in ("quick", "smart")}}
    for s in RUNS:
        metrics["systems"][s] = summarize([r for r in rows if r["system"] == s], manifest["systems"][s])
    write(OUT / "review.html", review_page(rows))
    save_csv("answers.csv", rows)
    save_csv("review.csv", [r for r in rows if not r["gold"] or r["bad_citation"] or
                            r["correct_full"] != r["supported_full"] or r["restored_cited"]])
    write(OUT / "summary.json", json.dumps(metrics, ensure_ascii=False, indent=2) + "\n")
    write(OUT / "report.md", report(metrics))
    print(OUT / "report.md")


if __name__ == "__main__":
    main()
