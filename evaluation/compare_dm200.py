#!/usr/bin/env python3
"""Generate 3-way DM200 comparison report: DocuMind vs WeKnora Quick Answer vs WeKnora Smart Reasoning."""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import knowledge_base, require  # noqa: E402
from score_dm200 import (  # noqa: E402
    CorpusIndex,
    compute_retrieval_group,
    dec4,
    ms_str,
    pct,
    read_dataset,
    read_jsonl_latest_by_qid,
)


def compute_documind_per_question(dm_dir: Path) -> Dict[int, Dict[str, Any]]:
    cfg = json.loads((dm_dir / "config.json").read_text(encoding="utf-8"))
    kb_id = str((cfg.get("knowledge_base") or {}).get("id") or knowledge_base() or "")
    corpus_idx = CorpusIndex(kb_id)
    dataset = read_dataset()
    preds = read_jsonl_latest_by_qid(dm_dir / "predictions.jsonl")
    traces = read_jsonl_latest_by_qid(dm_dir / "traces.jsonl")

    out: Dict[int, Dict[str, Any]] = {}
    for qid, pred in preds.items():
        ds = dataset[qid]
        tr = traces.get(qid) or {}
        gold_pids = [int(p) for p in (ds.get("pids") or [])]
        gold_set = set(gold_pids)
        status = str(pred.get("status") or "FAILED")
        trace_complete = bool(tr.get("trace_complete"))
        nodes = tr.get("nodes") or []
        ret_node = next((n for n in reversed(nodes) if n.get("nodeType") == "RETRIEVAL"), None)
        prompt_node = next((n for n in reversed(nodes) if n.get("nodeType") == "PROMPT"), None)
        ret_extra = (ret_node or {}).get("extra") or {}
        prompt_extra = (prompt_node or {}).get("extra") or {}
        stages = ret_extra.get("stages") or {}
        has_fu = "followUp/selected" in stages
        final_stage = "followUp/selected" if has_fu else "selected"
        cand_list = stages.get(final_stage) or []

        mapping_error = False
        final_slots: List[Set[int]] = []
        final_union: Set[int] = set()
        for c in cand_list:
            pids, err = corpus_idx.map_chunk_to_pids(str(c.get("chunkId") or ""))
            if err:
                mapping_error = True
                final_slots.append(set())
            else:
                pset = set(pids)
                final_slots.append(pset)
                final_union.update(pset)

        ev_count = int(ret_extra.get("evidenceCount") or 0)
        sent_citations = prompt_extra.get("sent") if ev_count > 0 else []
        sent_pids: Set[int] = set()
        for cit in (sent_citations or []):
            pids, ferr, _ = corpus_idx.map_sent_citation_to_pids(str(cit.get("chunkId") or ""), str(cit.get("snippet") or ""))
            if ferr:
                mapping_error = True
            sent_pids.update(pids)

        scorable = status == "SUCCESS" and trace_complete and bool(ret_node) and ("stages" in ret_extra) and not mapping_error

        top5_slots = final_slots[:5]
        top5_pids: Set[int] = set()
        for sp in top5_slots:
            top5_pids.update(sp)

        r5 = mrr5 = mrr5_d = c5 = cr = cch = r8 = None
        if scorable and ds["answerable"] and gold_set:
            g_len = len(gold_set)
            r5 = len(top5_pids & gold_set) / g_len
            r8 = len(final_union & gold_set) / g_len
            c5 = 1.0 if gold_set <= top5_pids else 0.0
            cr = len(sent_pids & gold_set) / g_len
            cch = 1.0 if gold_set <= sent_pids else 0.0
            mrr5 = 0.0
            for idx, sp in enumerate(top5_slots, 1):
                if sp & gold_set:
                    mrr5 = 1.0 / idx
                    break
            dedup: List[int] = []
            seen: Set[int] = set()
            for sp in final_slots:
                for p in sorted(sp):
                    if p not in seen:
                        seen.add(p)
                        dedup.append(p)
            mrr5_d = 0.0
            for idx, p in enumerate(dedup[:5], 1):
                if p in gold_set:
                    mrr5_d = 1.0 / idx
                    break

        out[qid] = {
            "qid": qid,
            "source": ds["source"],
            "question_type": ds["question_type"],
            "answerable": bool(ds["answerable"]),
            "bucket": "unanswerable" if not ds["answerable"] else ("single" if len(gold_pids) == 1 else "multi"),
            "question": ds["question"],
            "gold_pids": gold_pids,
            "status": status,
            "retrieval_scorable": scorable,
            "recall_at_5": r5,
            "mrr_at_5": mrr5,
            "mrr_at_5_dedup": mrr5_d,
            "complete_hit_at_5": c5,
            "context_recall": cr,
            "context_complete_hit": cch,
            "recall_at_8": r8,
            "top5_pids": sorted(top5_pids),
            "sent_pids": sorted(sent_pids),
        }
    return out


def delta_pct(a: Optional[float], b: Optional[float]) -> str:
    if a is None or b is None:
        return "缺失"
    return f"{(a - b) * 100:+.2f} pp"


def main() -> None:
    parser = argparse.ArgumentParser(description="Compare DocuMind vs WeKnora Quick Answer vs WeKnora Smart Reasoning on DM200.")
    parser.add_argument("--documind", default=str(HERE / "results/dm200/run_001"))
    parser.add_argument("--quick", default=str(HERE / "results/dm200/weknora_quick_answer"))
    parser.add_argument("--smart", default=str(HERE / "results/dm200/weknora_smart_reasoning"))
    parser.add_argument("--out-dir", default=str(HERE / "results/dm200"))
    args = parser.parse_args()

    dm_dir = Path(args.documind).resolve()
    qa_dir = Path(args.quick).resolve()
    sr_dir = Path(args.smart).resolve()
    out_dir = Path(args.out_dir).resolve()

    for d in (dm_dir, qa_dir, sr_dir):
        require((d / "metrics.json").exists(), f"Missing metrics.json in {d}")

    dm_m = json.loads((dm_dir / "metrics.json").read_text(encoding="utf-8"))
    qa_m = json.loads((qa_dir / "metrics.json").read_text(encoding="utf-8"))
    sr_m = json.loads((sr_dir / "metrics.json").read_text(encoding="utf-8"))

    dm_pq = compute_documind_per_question(dm_dir)
    qa_pq = read_jsonl_latest_by_qid(qa_dir / "per_question.jsonl")
    sr_pq = read_jsonl_latest_by_qid(sr_dir / "per_question.jsonl")

    dataset = read_dataset()
    common_ans_qids = sorted(
        qid
        for qid, ds in dataset.items()
        if ds["answerable"]
        and qid in dm_pq and dm_pq[qid]["retrieval_scorable"]
        and qid in qa_pq and qa_pq[qid]["retrieval_scorable"]
        and qid in sr_pq and sr_pq[qid]["retrieval_scorable"]
    )
    common_single = [q for q in common_ans_qids if dm_pq[q]["bucket"] == "single"]
    common_multi = [q for q in common_ans_qids if dm_pq[q]["bucket"] == "multi"]

    def grp_stats(pq_map: Dict[int, Dict[str, Any]], qids: List[int]) -> Dict[str, Any]:
        return compute_retrieval_group([pq_map[q] for q in qids], len(qids))

    common_paired = {
        "common_answerable_count": len(common_ans_qids),
        "common_single_count": len(common_single),
        "common_multi_count": len(common_multi),
        "documind": {
            "all_answerable": grp_stats(dm_pq, common_ans_qids),
            "single_evidence": grp_stats(dm_pq, common_single),
            "multi_evidence": grp_stats(dm_pq, common_multi),
        },
        "weknora_quick_answer": {
            "all_answerable": grp_stats(qa_pq, common_ans_qids),
            "single_evidence": grp_stats(qa_pq, common_single),
            "multi_evidence": grp_stats(qa_pq, common_multi),
        },
        "weknora_smart_reasoning": {
            "all_answerable": grp_stats(sr_pq, common_ans_qids),
            "single_evidence": grp_stats(sr_pq, common_single),
            "multi_evidence": grp_stats(sr_pq, common_multi),
        },
    }

    # Win / loss / tie on common answerable set (Context Recall & Recall@5)
    def wlt(a_map: Dict[int, Dict[str, Any]], b_map: Dict[int, Dict[str, Any]], field: str) -> Dict[str, Any]:
        wins = losses = ties = 0
        win_qids: List[int] = []
        loss_qids: List[int] = []
        for q in common_ans_qids:
            va = float(a_map[q][field])
            vb = float(b_map[q][field])
            if va > vb + 1e-6:
                wins += 1
                win_qids.append(q)
            elif vb > va + 1e-6:
                losses += 1
                loss_qids.append(q)
            else:
                ties += 1
        return {"wins": wins, "losses": losses, "ties": ties, "win_qids": win_qids[:15], "loss_qids": loss_qids[:15]}

    pairwise = {
        "documind_vs_quick_recall5": wlt(dm_pq, qa_pq, "recall_at_5"),
        "documind_vs_quick_context_recall": wlt(dm_pq, qa_pq, "context_recall"),
        "documind_vs_smart_recall5": wlt(dm_pq, sr_pq, "recall_at_5"),
        "documind_vs_smart_context_recall": wlt(dm_pq, sr_pq, "context_recall"),
    }

    comp_json = {
        "systems": {
            "documind": dm_m,
            "weknora_quick_answer": qa_m,
            "weknora_smart_reasoning": sr_m,
        },
        "common_paired": common_paired,
        "pairwise": pairwise,
    }
    (out_dir / "comparison_metrics.json").write_text(
        json.dumps(comp_json, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    lines: List[str] = []
    lines.append("# DocuMind vs WeKnora (Quick Answer / Smart Reasoning) DM200 同模型对比测评报告")
    lines.append("")
    lines.append("> 同模型底座：`BAAI/bge-m3` (1,024 维向量) + `BAAI/bge-reranker-v2-m3` + `workbuddy/deepseek-v4.1-flash`；同一套冻结 DM200 语料（47 文件 / 24,265 段落 / 200 题，180 可回答 + 20 无答案），全程关闭联网搜索。")
    lines.append("> 分块差异说明：DocuMind 采用 `heading / 4096 / overlap=0`（32,254 分块）；WeKnora 采用默认 `auto / 2048 / overlap=0`。")
    lines.append("> 口径说明：WeKnora `smart-reasoning`（`agent-chat`）通过多轮 `search_knowledge` / `read_document` 工具调用把证据送入模型上下文，而不回填 `knowledge_references`；其 `Recall@5 / MRR@5 / Complete Hit@5` 按全流程去重后前 5 个工具返回分块（按首次出现顺序）统计，`Context Recall` 按工具返回并集覆盖率统计。")
    lines.append("")

    lines.append("## 一、总体表现对比（各自全部有效题）")
    lines.append("")
    lines.append("| 系统 / 模式 | 有效可回答 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall | 请求成功率 | 客户端 TTFT P50 / P95 | 完整耗时 P50 / P95 |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for label, m in [
        ("DocuMind (`v3/chat` + DeepSeek JEV + FollowUp)", dm_m),
        ("WeKnora Quick Answer (`knowledge-chat`)", qa_m),
        ("WeKnora Smart Reasoning (`agent-chat` · `tool_results`)", sr_m),
    ]:
        ov = m["retrieval"]["all_answerable"]
        pf = m["performance"]
        lines.append(
            f"| {label} | {ov['scored_questions']}/{ov['total_questions']} | "
            f"{pct(ov['recall_at_5'])} | {dec4(ov['mrr_at_5'])} | {pct(ov['complete_hit_at_5'])} | {pct(ov['context_recall'])} | "
            f"{pct(pf['request_success_rate'])} | "
            f"{ms_str(pf['client_ttft_ms']['p50'])} / {ms_str(pf['client_ttft_ms']['p95'])} | "
            f"{ms_str(pf['client_latency_ms']['p50'])} / {ms_str(pf['client_latency_ms']['p95'])} |"
        )
    lines.append("")
    qa_chunks = qa_m.get("avg_context_chunks")
    sr_tr = sr_m.get("tool_retrieval") or {}
    lines.append(
        f"- **上下文开销补充**：WeKnora Quick Answer 平均每题带入 `{qa_chunks}` 个分块；"
        f"WeKnora Smart Reasoning 平均每题 `agent_steps={sr_tr.get('avg_agent_steps')}`、"
        f"有效工具调用 `{sr_tr.get('avg_tool_calls')}` 次（`search_knowledge={sr_tr.get('avg_search_calls')}` / "
        f"`read_document={sr_tr.get('avg_read_doc_calls')}`）、去重后带入 `{sr_m.get('avg_context_chunks')}` 个分块。"
    )
    lines.append("")

    lines.append(f"## 二、严格配对有效集对比（共同有效可回答题 N={len(common_ans_qids)}，单证据 {len(common_single)} / 多证据 {len(common_multi)}）")
    lines.append("")
    lines.append("| 题目分组 | 系统 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---|---:|---:|---:|---:|")
    for g_label, g_key in [("全部可回答", "all_answerable"), ("单证据题", "single_evidence"), ("多证据题", "multi_evidence")]:
        for s_label, s_key in [
            ("DocuMind", "documind"),
            ("WeKnora Quick Answer", "weknora_quick_answer"),
            ("WeKnora Smart Reasoning", "weknora_smart_reasoning"),
        ]:
            g = common_paired[s_key][g_key]
            lines.append(
                f"| {g_label} | {s_label} | {pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
            )
    lines.append("")

    dm_c = common_paired["documind"]["all_answerable"]
    qa_c = common_paired["weknora_quick_answer"]["all_answerable"]
    sr_c = common_paired["weknora_smart_reasoning"]["all_answerable"]
    lines.append(
        f"- **DocuMind vs WeKnora Quick Answer（共同有效集）**："
        f"Recall@5 {delta_pct(dm_c['recall_at_5'], qa_c['recall_at_5'])}，"
        f"Complete Hit@5 {delta_pct(dm_c['complete_hit_at_5'], qa_c['complete_hit_at_5'])}，"
        f"Context Recall {delta_pct(dm_c['context_recall'], qa_c['context_recall'])}。"
    )
    lines.append(
        f"- **DocuMind vs WeKnora Smart Reasoning（共同有效集）**："
        f"Recall@5 {delta_pct(dm_c['recall_at_5'], sr_c['recall_at_5'])}，"
        f"Complete Hit@5 {delta_pct(dm_c['complete_hit_at_5'], sr_c['complete_hit_at_5'])}，"
        f"Context Recall {delta_pct(dm_c['context_recall'], sr_c['context_recall'])}。"
    )
    lines.append("")

    lines.append("## 三、分题源指标对比（各自有效可回答题）")
    lines.append("")
    lines.append("| 题源 | 系统 | 有效计分 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---|---:|---:|---:|---:|---:|")
    for src in sorted(dm_m["retrieval"]["by_source"].keys()):
        for s_label, m in [
            ("DocuMind", dm_m),
            ("WeKnora Quick Answer", qa_m),
            ("WeKnora Smart Reasoning", sr_m),
        ]:
            g = m["retrieval"]["by_source"][src]
            lines.append(
                f"| {src} | {s_label} | {g['scored_questions']}/{g['total_questions']} | "
                f"{pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
            )
    lines.append("")

    lines.append("## 四、逐题胜负统计（共同有效集）")
    lines.append("")
    for title, key in [
        ("DocuMind vs WeKnora Quick Answer (`Recall@5`)", "documind_vs_quick_recall5"),
        ("DocuMind vs WeKnora Quick Answer (`Context Recall`)", "documind_vs_quick_context_recall"),
        ("DocuMind vs WeKnora Smart Reasoning (`Recall@5`)", "documind_vs_smart_recall5"),
        ("DocuMind vs WeKnora Smart Reasoning (`Context Recall`)", "documind_vs_smart_context_recall"),
    ]:
        w = pairwise[key]
        lines.append(f"- **{title}**：DocuMind 胜 **{w['wins']}** / 平 **{w['ties']}** / 负 **{w['losses']}**（胜示例 QID: `{w['win_qids']}`；负示例 QID: `{w['loss_qids']}`）")
    lines.append("")

    lines.append("## 五、20 道无答案题概况（待离线 Judge 评判）")
    lines.append("")
    lines.append("| 系统 | 成功题数 | 平均附带 `knowledge_references` | 平均检索送入上下文分块数 |")
    lines.append("|---|---:|---:|---:|")
    for s_label, m in [
        ("DocuMind", dm_m),
        ("WeKnora Quick Answer", qa_m),
        ("WeKnora Smart Reasoning", sr_m),
    ]:
        u = m["unanswerable"]
        ctx_ch = u.get("avg_context_chunks")
        ctx_str = f"{ctx_ch}" if ctx_ch is not None else "—"
        lines.append(f"| {s_label} | {u['succeeded']}/{u['count']} | {u['avg_citation_count']} | {ctx_str} |")
    lines.append("")

    (out_dir / "comparison_report.md").write_text("\n".join(lines), encoding="utf-8")
    print(f"Wrote {out_dir / 'comparison_metrics.json'} and {out_dir / 'comparison_report.md'}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
