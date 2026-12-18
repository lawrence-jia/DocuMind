#!/usr/bin/env python3
"""Score DM200 evaluation predictions and traces, producing metrics.json, failures.jsonl, and report.md."""
from __future__ import annotations

import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
from dataclasses import dataclass
import json
import math
import os
import re
import sqlite3
import sys
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import COLLECTION, DATA, LOCK, knowledge_base, require, sql  # noqa: E402

HEADER_ONLY_RE = re.compile(r"^##\s+Passage\s+\d+\s*$")
LOG_PATH_DEFAULT = ROOT / "deploy" / "run" / "documind.log"


@dataclass(frozen=True)
class PassageSpan:
    pid: int
    source: str
    part: str
    body_start: int
    body_end: int


@dataclass(frozen=True)
class ChunkInfo:
    chunk_id: str
    doc_id: str
    doc_name: str
    start_offset: int
    end_offset: int
    parse_version: int
    content: str


class CorpusIndex:
    """Exact offset index mapping chunks and sent snippets back to DM200 Passage IDs."""

    def __init__(self, kb_id: str) -> None:
        self.kb_id = kb_id
        self.doc_texts: Dict[str, str] = {}
        self.doc_spans: Dict[str, List[PassageSpan]] = {}
        self.doc_starts: Dict[str, List[int]] = {}
        self.passage_meta: Dict[int, PassageSpan] = {}
        self.passage_bodies: Dict[int, str] = {}
        self.chunks: Dict[str, ChunkInfo] = {}
        self._load_sqlite_passages()
        self._load_pg_chunks()

    def _load_sqlite_passages(self) -> None:
        with sqlite3.connect((DATA / "dm200.sqlite").as_uri() + "?mode=ro", uri=True) as db:
            rows = db.execute(
                "SELECT pid, source, part, body FROM passages ORDER BY part, pid"
            ).fetchall()
        require(len(rows) == LOCK["passages"], f"Unexpected passages row count: {len(rows)}")

        by_part: Dict[str, List[Tuple[int, str, str]]] = defaultdict(list)
        for pid, source, part, body in rows:
            by_part[part].append((int(pid), str(source), str(body)))

        for part, items in sorted(by_part.items()):
            buf: List[str] = []
            spans: List[PassageSpan] = []
            cur = 0
            for pid, source, body in items:
                header = f"## Passage {pid}\n\n"
                cleaned_body = body.replace("\x00", "").replace("\ufeff", "")
                body_start = cur + len(header)
                body_end = body_start + len(cleaned_body)
                buf.append(header)
                buf.append(cleaned_body)
                buf.append("\n\n")
                cur = body_end + 2
                span = PassageSpan(
                    pid=pid,
                    source=source,
                    part=part,
                    body_start=body_start,
                    body_end=body_end,
                )
                spans.append(span)
                self.passage_meta[pid] = span
                self.passage_bodies[pid] = cleaned_body

            rebuilt = "".join(buf)
            disk_cleaned = (
                (DATA / "upload" / part)
                .read_text(encoding="utf-8")
                .replace("\x00", "")
                .replace("\ufeff", "")
            )
            require(
                rebuilt == disk_cleaned,
                f"Reconstructed passage offsets do not match upload file: {part}",
            )
            self.doc_texts[part] = rebuilt
            self.doc_spans[part] = spans
            self.doc_starts[part] = [s.body_start for s in spans]

    def _load_pg_chunks(self) -> None:
        raw = sql(
            f"""
            SET paradedb.planner_warnings=off;
            SELECT json_build_array(
                c.id, c.doc_id, d.doc_name, c.start_offset, c.end_offset,
                coalesce(c.parse_version, 0), c.content
            )
            FROM t_knowledge_chunk c
            JOIN t_knowledge_document d ON d.id = c.doc_id
            WHERE c.kb_id='{self.kb_id}' AND c.deleted=0 AND c.published AND c.enabled=1 AND c.chunk_type='text'
            ORDER BY d.doc_name, c.chunk_index;
            """
        )
        for line in raw.splitlines():
            if not line.strip():
                continue
            cid, doc_id, doc_name, start_off, end_off, parse_ver, content = json.loads(line)
            self.chunks[str(cid)] = ChunkInfo(
                chunk_id=str(cid),
                doc_id=str(doc_id),
                doc_name=str(doc_name),
                start_offset=int(start_off),
                end_offset=int(end_off),
                parse_version=int(parse_ver),
                content=str(content),
            )
        require(len(self.chunks) > 0, "No DM200 chunks loaded from PostgreSQL")

    def map_span_to_pids(self, doc_name: str, span_start: int, span_end: int) -> List[int]:
        if span_end <= span_start or doc_name not in self.doc_spans:
            return []
        spans = self.doc_spans[doc_name]
        starts = self.doc_starts[doc_name]
        text = self.doc_texts[doc_name]
        # Every passage body ends before the next starts; find first index where body_start >= span_end.
        hi = bisect_right(starts, span_end - 1)
        matched: List[int] = []
        # Scan backwards from hi - 1 while passage could overlap span_start.
        idx = hi - 1
        while idx >= 0:
            sp = spans[idx]
            if sp.body_end <= span_start:
                break
            ov_start = max(span_start, sp.body_start)
            ov_end = min(span_end, sp.body_end)
            if ov_end > ov_start and text[ov_start:ov_end].strip():
                matched.append(sp.pid)
            idx -= 1
        matched.reverse()
        return matched

    def map_chunk_to_pids(self, chunk_id: str) -> Tuple[List[int], Optional[str]]:
        info = self.chunks.get(chunk_id)
        if info is None:
            return [], f"chunk_id_missing:{chunk_id}"
        return self.map_span_to_pids(info.doc_name, info.start_offset, info.end_offset), None

    def map_sent_citation_to_pids(
        self, chunk_id: str, snippet: str
    ) -> Tuple[List[int], Optional[str], Optional[str]]:
        """
        Recover actual body spans sent to LLM from RagPromptBuilder.extractRelevantSnippet output.
        Returns (pids, fatal_error, warning_note).
        """
        info = self.chunks.get(chunk_id)
        if info is None:
            return [], f"sent_chunk_id_missing:{chunk_id}", None
        if not snippet or not snippet.strip():
            return [], None, None

        full = info.content
        s = info.start_offset
        e = info.end_offset

        if snippet == full:
            return self.map_span_to_pids(info.doc_name, s, e), None, None

        if full.startswith(snippet):
            return self.map_span_to_pids(info.doc_name, s, s + len(snippet)), None, None

        spans: List[Tuple[int, int]] = []
        rest = snippet
        first_nl = full.find("\n")
        if first_nl > 0:
            first_line_raw = full[:first_nl]
            first_line = first_line_raw.strip()
            prefix = first_line + "\n...\n"
            if first_line and snippet.startswith(prefix):
                rest = snippet[len(prefix) :]
                if not HEADER_ONLY_RE.match(first_line):
                    spans.append((s, s + len(first_line_raw)))

        # Candidate window bodies accounting for leading "..." and trailing "..." (plus hard truncation).
        lead_variants: List[str] = [rest]
        if rest.startswith("..."):
            lead_variants.insert(0, rest[3:])

        body_variants: List[str] = []
        for lv in lead_variants:
            if lv.endswith("..."):
                body_variants.append(lv[:-3])
            for trim in (0, 1, 2, 3):
                if trim == 0:
                    body_variants.append(lv)
                elif len(lv) > trim and lv.endswith("." * trim):
                    body_variants.append(lv[:-trim])

        matched_pos = -1
        matched_len = 0
        for cand in body_variants:
            if len(cand) < 8:
                continue
            pos = full.find(cand)
            if pos >= 0:
                matched_pos = pos
                matched_len = len(cand)
                break

        warning: Optional[str] = None
        if matched_pos >= 0:
            spans.append((s + matched_pos, s + matched_pos + matched_len))
            pids: List[int] = []
            seen: Set[int] = set()
            for a, b in spans:
                for p in self.map_span_to_pids(info.doc_name, a, b):
                    if p not in seen:
                        seen.add(p)
                        pids.append(p)
            return pids, None, None

        # Conservative normalized-body fallback (never award blind chunk-level credit).
        warning = f"snippet_alignment_fallback:chunk={chunk_id}"
        chunk_pids = self.map_span_to_pids(info.doc_name, s, e)
        non_header_lines = [
            ln.strip()
            for ln in rest.splitlines()
            if ln.strip() and ln.strip() != "..." and not HEADER_ONLY_RE.match(ln.strip())
        ]
        if not non_header_lines:
            return [], None, warning

        norm_probe = re.sub(r"\s+", " ", " ".join(non_header_lines)).strip()
        if norm_probe.startswith("..."):
            norm_probe = norm_probe[3:].strip()
        if norm_probe.endswith("..."):
            norm_probe = norm_probe[:-3].strip()

        matched_pids: List[int] = []
        if len(norm_probe) >= 20:
            for pid in chunk_pids:
                norm_body = re.sub(r"\s+", " ", self.passage_bodies[pid]).strip()
                if norm_probe in norm_body:
                    matched_pids.append(pid)
                    continue
                # Try longest non-header line >= 20 chars in case snippet spans two passages
                for ln in non_header_lines:
                    norm_ln = re.sub(r"\s+", " ", ln).strip()
                    if len(norm_ln) >= 20 and norm_ln in norm_body:
                        matched_pids.append(pid)
                        break

        return matched_pids, None, warning


def read_dataset() -> Dict[int, Dict[str, Any]]:
    rows: Dict[int, Dict[str, Any]] = {}
    with (DATA / "dataset.jsonl").open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            rows[int(obj["qid"])] = obj
    require(len(rows) == LOCK["questions"], f"Expected {LOCK['questions']} dataset rows, got {len(rows)}")
    return rows


def read_jsonl_latest_by_qid(path: Path) -> Dict[int, Dict[str, Any]]:
    records: Dict[int, Dict[str, Any]] = {}
    if not path.exists():
        return records
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            records[int(obj["qid"])] = obj
    return records


def read_all_jsonl(path: Path) -> List[Dict[str, Any]]:
    if not path.exists():
        return []
    out: List[Dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                out.append(json.loads(line))
    return out


def percentile(values: List[float], p: float) -> Optional[float]:
    if not values:
        return None
    s = sorted(values)
    if len(s) == 1:
        return round(float(s[0]), 2)
    idx = (len(s) - 1) * (p / 100.0)
    lo = math.floor(idx)
    hi = math.ceil(idx)
    if lo == hi:
        return round(float(s[lo]), 2)
    frac = idx - lo
    return round(float(s[lo] * (1.0 - frac) + s[hi] * frac), 2)


def summarize_numbers(values: List[float]) -> Dict[str, Any]:
    if not values:
        return {"count": 0, "p50": None, "p95": None, "mean": None, "min": None, "max": None}
    return {
        "count": len(values),
        "p50": percentile(values, 50.0),
        "p95": percentile(values, 95.0),
        "mean": round(sum(values) / len(values), 2),
        "min": round(min(values), 2),
        "max": round(max(values), 2),
    }


def scan_backend_log_windows(config: Dict[str, Any]) -> Dict[str, Any]:
    windows = config.get("log_windows") or []
    patterns = {
        "jev_fallback_to_rerank": re.compile(r"JEV 上下文判别未完成，回退至常规 Rerank"),
        "rerank_fallback_to_rrf": re.compile(r"Rerank 未完成，使用 RRF 候选排序"),
        "jev_sufficiency_unavailable": re.compile(r"JEV EVIDENCE_SUFFICIENCY unavailable"),
        "supplemental_query_unavailable": re.compile(r"Supplemental query unavailable"),
        "http_429_mentions": re.compile(r"\b429\b|Too Many Requests"),
        "rag_task_failed_logs": re.compile(r"RAG task .* failed"),
    }
    counts: Dict[str, int] = {k: 0 for k in patterns}
    if not windows or not LOG_PATH_DEFAULT.exists():
        return {"status": "unavailable", "bytes_scanned": 0, "counts": counts}

    cur_inode = LOG_PATH_DEFAULT.stat().st_ino
    cur_size = LOG_PATH_DEFAULT.stat().st_size
    intervals: List[Tuple[int, int]] = []
    skipped_rotated = 0
    for w in windows:
        if w.get("start_inode") not in (None, cur_inode) or w.get("end_inode") not in (None, cur_inode):
            skipped_rotated += 1
            continue
        s = max(0, int(w.get("start_byte") or 0))
        e = min(cur_size, int(w.get("end_byte") or 0))
        if e > s:
            intervals.append((s, e))

    intervals.sort()
    merged: List[Tuple[int, int]] = []
    for s, e in intervals:
        if merged and s <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], e))
        else:
            merged.append((s, e))

    bytes_scanned = 0
    with LOG_PATH_DEFAULT.open("rb") as f:
        for s, e in merged:
            f.seek(s)
            chunk = f.read(e - s).decode("utf-8", errors="replace")
            bytes_scanned += e - s
            for line in chunk.splitlines():
                for key, pat in patterns.items():
                    if pat.search(line):
                        counts[key] += 1

    return {
        "status": "ok" if skipped_rotated == 0 else f"partial_rotated_{skipped_rotated}",
        "bytes_scanned": bytes_scanned,
        "counts": counts,
    }


def compute_retrieval_group(items: List[Dict[str, Any]], total_in_group: int) -> Dict[str, Any]:
    scorable = [x for x in items if x["retrieval_scorable"]]
    excluded = [x["qid"] for x in items if not x["retrieval_scorable"]]
    n = len(scorable)
    if n == 0:
        return {
            "total_questions": total_in_group,
            "scored_questions": 0,
            "excluded_count": len(excluded),
            "excluded_qids": excluded,
            "recall_at_5": None,
            "mrr_at_5": None,
            "complete_hit_at_5": None,
            "context_recall": None,
            "context_complete_hit": None,
            "recall_at_8": None,
        }
    return {
        "total_questions": total_in_group,
        "scored_questions": n,
        "excluded_count": len(excluded),
        "excluded_qids": excluded,
        "recall_at_5": round(sum(x["recall_at_5"] for x in scorable) / n, 4),
        "mrr_at_5": round(sum(x["mrr_at_5"] for x in scorable) / n, 4),
        "complete_hit_at_5": round(sum(x["complete_hit_at_5"] for x in scorable) / n, 4),
        "context_recall": round(sum(x["context_recall"] for x in scorable) / n, 4),
        "context_complete_hit": round(sum(x["context_complete_hit"] for x in scorable) / n, 4),
        "recall_at_8": round(sum(x["recall_at_8"] for x in scorable) / n, 4),
        "recall_at_5_dedup_mrr": round(sum(x["mrr_at_5_dedup"] for x in scorable) / n, 4),
    }


def pct(val: Optional[float]) -> str:
    return "缺失" if val is None else f"{val * 100:.2f}%"


def dec4(val: Optional[float]) -> str:
    return "缺失" if val is None else f"{val:.4f}"


def ms_str(val: Optional[float]) -> str:
    return "缺失" if val is None else f"{val:,.1f} ms"


def diagnose_loss_stage(q_eval: Dict[str, Any]) -> str:
    if not q_eval["retrieval_scorable"]:
        return "diagnostic_or_request_error"
    if q_eval["context_complete_hit"] >= 1.0:
        return "none_complete"
    gold = set(q_eval["gold_pids"])
    sp = q_eval["stage_pids"]
    coarse = sp.get("coarse_union", set())
    if not (gold <= coarse):
        return "1_missed_in_coarse_recall"
    fused = sp.get("fused_union", set())
    if not (gold <= fused):
        return "2_lost_at_fusion_or_budget"
    reranked = sp.get("reranked_union", set())
    if not (gold <= reranked):
        return "3_lost_at_rerank_jev_or_bge"
    pre_sel = sp.get("selected", set())
    if q_eval["follow_up_triggered"]:
        post_sel = sp.get("followUp/selected", set())
        if (gold <= pre_sel) and not (gold <= post_sel):
            return "5_lost_during_followup"
        if not (gold <= post_sel):
            return "4_lost_at_mmr_or_topk_selection"
    else:
        if not (gold <= pre_sel):
            return "4_lost_at_mmr_or_topk_selection"
    return "6_lost_at_prompt_context_cropping"


def build_markdown_report(
    run_dir: Path, config: Dict[str, Any], metrics: Dict[str, Any], q_evals: List[Dict[str, Any]]
) -> str:
    lines: List[str] = []
    ov = metrics["retrieval"]["all_answerable"]
    sg = metrics["retrieval"]["single_evidence"]
    mt = metrics["retrieval"]["multi_evidence"]
    fu = metrics["follow_up"]
    pf = metrics["performance"]
    ua = metrics["unanswerable"]

    lines.append(f"# DocuMind DM200 检索质量基线报告（{config.get('run_id', run_dir.name)}）")
    lines.append("")
    lines.append("## 一、实验元信息与可复现快照")
    lines.append("")
    lines.append("| 项目 | 配置 / 值 |")
    lines.append("|---|---|")
    lines.append(f"| 运行时间 | `{config.get('started_at')}` ~ `{config.get('updated_at')}` |")
    git = config.get("git") or {}
    lines.append(
        f"| Git 状态 | 分支 `{git.get('branch')}`，HEAD `{git.get('head')}`，工作区脏状态：`{git.get('dirty')}`（{len(git.get('status_short') or [])} 项变更） |"
    )
    kb = config.get("knowledge_base") or {}
    lines.append(
        f"| 知识库 | `{kb.get('name')}` (ID `{kb.get('id')}`，集合 `{kb.get('collection_name')}`，{kb.get('doc_count')} 文件 / {kb.get('chunk_count'):,} 分块 / {kb.get('vector_count'):,} 向量) |"
    )
    ds_m = (config.get("dataset") or {}).get("manifest") or {}
    lines.append(
        f"| 数据集校验 | `dataset_sha256={str(ds_m.get('dataset_sha256', ''))[:16]}...`，`corpus_sha256={str(ds_m.get('corpus_sha256', ''))[:16]}...` |"
    )
    models = config.get("models") or {}
    lines.append(
        f"| 模型配置 | Embedding `{models.get('embedding')}` · Reranker `{models.get('reranker')}` · JEV `{models.get('jev')}` · Chat `{models.get('chat')}` · Judge `暂未引入` |"
    )
    ex = config.get("execution") or {}
    act = config.get("active_settings") or {}
    max_out = ex.get("max_output_tokens") or act.get("rag.chat.maxOutputTokens")
    pacer_info = ""
    if ex.get("jev_tpm_budget"):
        pacer_info = f" · JEV 限速 `{ex.get('jev_tpm_budget'):,}` TPM / `{ex.get('jev_rpm_budget')}` RPM"
    lines.append(
        f"| 关键开关 | 并发 `{ex.get('concurrency')}`{pacer_info} · `maxOutputTokens={max_out}` · 混合检索 `开启` · JEV `开启` · 动态补查 `开启` · Grounding `{ex.get('grounding_mode')}` · 检索诊断 `开启` · 反馈写入 `关闭` · 每题独立会话 |"
    )
    lines.append("")

    lines.append("## 二、总体检索质量指标（可回答题）")
    lines.append("")
    lines.append("> 说明：仅统计请求成功且链路诊断完整的有效样本，不将失败或诊断缺失题静默计为未命中。")
    lines.append("")
    lines.append("| 题目分组 | 总题数 | 有效计分 | 缺失/排除 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
    for label, g in [
        ("单证据题", sg),
        ("多证据题", mt),
        ("全部可回答题", ov),
    ]:
        lines.append(
            f"| {label} | {g['total_questions']} | {g['scored_questions']} | {g['excluded_count']} | "
            f"{pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
        )
    lines.append("")

    lines.append("## 三、分题源指标（可回答题）")
    lines.append("")
    lines.append("| 题源 | 总题数 | 有效计分 | 缺失 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
    for src, g in metrics["retrieval"]["by_source"].items():
        lines.append(
            f"| {src} | {g['total_questions']} | {g['scored_questions']} | {g['excluded_count']} | "
            f"{pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
        )
    lines.append("")

    lines.append("## 四、分题型指标（可回答题）")
    lines.append("")
    lines.append("| 题源 / 题型 | 总题数 | 有效计分 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|")
    for key, g in metrics["retrieval"]["by_source_and_type"].items():
        lines.append(
            f"| `{key}` | {g['total_questions']} | {g['scored_questions']} | "
            f"{pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
        )
    lines.append("")

    lines.append("## 五、阶段召回漏斗与动态补查效果")
    lines.append("")
    lines.append("### 1. 检索阶段漏斗（全部有效可回答题，按 Passage 覆盖率）")
    lines.append("")
    lines.append("| 阶段 | 平均证据覆盖率 | 完整命中题占比 |")
    lines.append("|---|---:|---:|")
    for st_name, st_val in metrics["stage_funnel"].items():
        lines.append(f"| {st_name} | {pct(st_val['recall'])} | {pct(st_val['complete_hit'])} |")
    lines.append("")

    lines.append("### 2. 动态补查效果（同请求阶段快照对比）")
    lines.append("")
    lines.append("> 注意：以下数据利用同一次请求中的 `selected` 与 `followUp/selected` 阶段快照对比，仅反映链路内部变化，不作为严格的因果对照组证明。")
    lines.append("")
    lines.append("| 指标 | 数值 |")
    lines.append("|---|---:|")
    lines.append(f"| 全量有效题补查触发率（含无答案题） | {fu['all_scored']['triggered']} / {fu['all_scored']['scored']} ({pct(fu['all_scored']['trigger_rate'])}) |")
    lines.append(f"| 可回答题补查触发率 | {fu['answerable']['triggered']} / {fu['answerable']['scored']} ({pct(fu['answerable']['trigger_rate'])}) |")
    lines.append(f"| 单证据题补查触发率 | {fu['single']['triggered']} / {fu['single']['scored']} ({pct(fu['single']['trigger_rate'])}) |")
    lines.append(f"| 多证据题补查触发率 | {fu['multi']['triggered']} / {fu['multi']['scored']} ({pct(fu['multi']['trigger_rate'])}) |")
    lines.append(f"| 无答案题补查触发率 | {fu['unanswerable']['triggered']} / {fu['unanswerable']['scored']} ({pct(fu['unanswerable']['trigger_rate'])}) |")
    tr_ans = fu["triggered_answerable_delta"]
    delta_str = "缺失" if tr_ans["coverage_delta"] is None else f"{tr_ans['coverage_delta'] * 100:+.2f} 个百分点"
    overall_delta_str = (
        "缺失"
        if fu["overall_answerable_coverage_delta"] is None
        else f"{fu['overall_answerable_coverage_delta'] * 100:+.2f} 个百分点"
    )
    lines.append(f"| 补查触发题（可回答）补查前覆盖率 | {pct(tr_ans['pre_coverage_mean'])} |")
    lines.append(f"| 补查触发题（可回答）补查后覆盖率 | {pct(tr_ans['post_coverage_mean'])} |")
    lines.append(f"| 补查触发题覆盖率净变化 | {delta_str} |")
    lines.append(f"| 全部可回答题总体覆盖率变化（未触发记 0） | {overall_delta_str} |")
    lines.append(
        f"| 补查后由证据不全变为完整的题数 | {tr_ans['incomplete_to_complete_count']}（题号：{tr_ans['incomplete_to_complete_qids'] or '无'}） |"
    )
    lines.append(
        f"| 补查导致已有标准证据丢失的题数 | {tr_ans['evidence_lost_count']}（题号：{tr_ans['evidence_lost_qids'] or '无'}） |"
    )
    lines.append(
        f"| 补查后由完整退化为不全的题数 | {tr_ans['complete_to_incomplete_count']}（题号：{tr_ans['complete_to_incomplete_qids'] or '无'}） |"
    )
    lines.append("")

    lines.append("## 六、性能与可靠性")
    lines.append("")
    lines.append("| 指标 | 结果 |")
    lines.append("|---|---:|")
    lines.append(f"| 请求成功率 | {pf['request_success_count']} / {pf['total_questions']} ({pct(pf['request_success_rate'])}) |")
    lines.append(f"| 诊断链路完整率 | {pf['trace_complete_count']} / {pf['total_questions']} ({pct(pf['trace_complete_rate'])}) |")
    lines.append(f"| 首字延迟 P50 / P95（客户端 SSE） | {ms_str(pf['client_ttft_ms']['p50'])} / {ms_str(pf['client_ttft_ms']['p95'])} |")
    lines.append(f"| 首字延迟 P50 / P95（服务端 Trace） | {ms_str(pf['server_ttft_ms']['p50'])} / {ms_str(pf['server_ttft_ms']['p95'])} |")
    lines.append(f"| 完整回答耗时 P50 / P95（客户端） | {ms_str(pf['client_latency_ms']['p50'])} / {ms_str(pf['client_latency_ms']['p95'])} |")
    lines.append(f"| 完整回答耗时 P50 / P95（服务端 Trace） | {ms_str(pf['server_duration_ms']['p50'])} / {ms_str(pf['server_duration_ms']['p95'])} |")
    lines.append(f"| 平均模型调用次数 | 缺失（当前 Trace 未记录单次请求的外部模型 HTTP 调用计数） |")
    ec = pf["error_counts"]
    lines.append(
        f"| 失败分类（超时 / 限流 / 模型或检索异常 / 其他） | {ec['timeout']} / {ec['rate_limited']} / {ec['model_or_retrieval_error']} / {ec['other']} |"
    )
    dc = pf["degradation_counts"]
    lines.append(
        f"| 降级统计（JEV 判别回退 Rerank / Rerank 回退 RRF / JEV 充分性 UNCHECKED / 补查生成失败 / 空召回直答） | "
        f"{dc['jev_fallback_to_rerank_logs']} / {dc['rerank_fallback_to_rrf_logs']} / {dc['jev_sufficiency_unchecked']} / {dc['supplemental_query_unavailable_logs']} / {dc['empty_retrieval_direct_fallback']} |"
    )
    lines.append("")

    lines.append("## 七、20 道无答案题概况（待离线 Judge 评判）")
    lines.append("")
    lines.append(
        f"20 道无答案题中请求成功 {ua['succeeded']}/{ua['count']} 题，完整生成回答已全部保存在 `predictions.jsonl`，"
        f"当前配置下（`groundingMode=HYBRID_LABELED`）触发动态补查 {ua['follow_up_triggered_count']} 题、"
        f"触发空召回直答（`direct` 模式）{ua['empty_retrieval_direct_fallback_count']} 题，"
        f"平均附带来源引用 {ua['avg_citation_count']} 条。拒答率、虚假引用与无依据断言将由后续离线 Judge 评判。"
    )
    lines.append("")

    lines.append("## 八、典型失败案例分析")
    lines.append("")
    loss_dist = metrics["failure_loss_stage_distribution"]
    lines.append("| 丢失 / 失败阶段 | 题数 |")
    lines.append("|---|---:|")
    for k, v in loss_dist.items():
        lines.append(f"| `{k}` | {v} |")
    lines.append("")

    cases = metrics["typical_failure_cases"]
    if not cases:
        lines.append("本轮无可回答题丢失或失败案例。")
    else:
        for c in cases:
            q_preview = c["question"].replace("\n", " ")
            if len(q_preview) > 120:
                q_preview = q_preview[:117] + "..."
            lines.append(
                f"- **Q{c['qid']}** (`{c['source']}/{c['question_type']}`, 判定阶段：`{c['loss_stage']}`)：{q_preview}"
            )
            lines.append(
                f"  - 标准证据：`{c['gold_pids']}` | Top-5 命中：`{c['top5_pids']}` | 实际送入正文：`{c['sent_pids']}` | 补查词：`{c['follow_up_queries']}` | Recall@5={c['recall_at_5']:.2f}, Context Recall={c['context_recall']:.2f}"
            )
    lines.append("")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description="Score DM200 run outputs.")
    parser.add_argument(
        "--run-dir",
        default=str(HERE / "results/dm200/run_001"),
        help="Run directory containing predictions.jsonl, traces.jsonl, config.json",
    )
    args = parser.parse_args()
    run_dir = Path(args.run_dir).resolve()
    config_path = run_dir / "config.json"
    pred_path = run_dir / "predictions.jsonl"
    trace_path = run_dir / "traces.jsonl"
    fail_path = run_dir / "failures.jsonl"

    require(config_path.exists() and pred_path.exists() and trace_path.exists(), f"Missing run files in {run_dir}")

    config = json.loads(config_path.read_text(encoding="utf-8"))
    dataset = read_dataset()
    preds = read_jsonl_latest_by_qid(pred_path)
    traces = read_jsonl_latest_by_qid(trace_path)
    kb_id = str((config.get("knowledge_base") or {}).get("id") or knowledge_base() or "")
    require(kb_id.isdigit(), f"Invalid kb_id: {kb_id}")

    corpus_idx = CorpusIndex(kb_id)

    # Preserve existing runtime failure records (anything not generated by score_dm200)
    existing_failures = [
        f for f in read_all_jsonl(fail_path) if f.get("source_tool") != "score_dm200"
    ]
    scoring_anomalies: List[Dict[str, Any]] = []

    def add_anomaly(qid: int, task_id: Optional[str], trace_id: Optional[str], stage: str, ftype: str, msg: str, severity: str = "error") -> None:
        scoring_anomalies.append(
            {
                "qid": qid,
                "task_id": task_id,
                "trace_id": trace_id,
                "stage": stage,
                "failure_type": ftype,
                "severity": severity,
                "http_status": None,
                "error_message": msg,
                "source_tool": "score_dm200",
            }
        )

    q_evals: List[Dict[str, Any]] = []
    client_ttfts: List[float] = []
    server_ttfts: List[float] = []
    client_lats: List[float] = []
    server_durs: List[float] = []
    error_counts = Counter({"timeout": 0, "rate_limited": 0, "model_or_retrieval_error": 0, "other": 0})
    jev_unchecked_count = 0
    empty_direct_count = 0

    for qid in sorted(preds.keys()):
        pred = preds[qid]
        ds = dataset[qid]
        tr = traces.get(qid) or {}
        task_id = pred.get("task_id")
        trace_id = pred.get("trace_id") or tr.get("trace_id")

        gold_pids = [int(p) for p in (ds.get("pids") or [])]
        gold_set = set(gold_pids)
        status = str(pred.get("status") or "FAILED")
        trace_complete = bool(tr.get("trace_complete"))

        if status == "SUCCESS":
            if pred.get("client_ttft_ms") is not None:
                client_ttfts.append(float(pred["client_ttft_ms"]))
            if pred.get("server_ttft_ms") is not None:
                server_ttfts.append(float(pred["server_ttft_ms"]))
            if pred.get("client_latency_ms") is not None:
                client_lats.append(float(pred["client_latency_ms"]))
            if pred.get("server_duration_ms") is not None:
                server_durs.append(float(pred["server_duration_ms"]))
        else:
            cat = str(pred.get("failure_category") or "other")
            if cat == "timeout":
                error_counts["timeout"] += 1
            elif cat == "rate_limited":
                error_counts["rate_limited"] += 1
            elif cat == "model_or_retrieval_error":
                error_counts["model_or_retrieval_error"] += 1
            else:
                error_counts["other"] += 1

        nodes = tr.get("nodes") or []
        ret_node = next((n for n in reversed(nodes) if n.get("nodeType") == "RETRIEVAL"), None)
        prompt_node = next((n for n in reversed(nodes) if n.get("nodeType") == "PROMPT"), None)
        llm_node = next((n for n in reversed(nodes) if n.get("nodeType") == "LLM_PROVIDER"), None)

        ret_extra = (ret_node or {}).get("extra") or {}
        prompt_extra = (prompt_node or {}).get("extra") or {}
        llm_extra = (llm_node or {}).get("extra") or {}

        if status == "SUCCESS" and ret_extra.get("evidenceStatus") == "UNCHECKED":
            jev_unchecked_count += 1
        if status == "SUCCESS" and llm_extra.get("mode") == "direct":
            empty_direct_count += 1

        stages = ret_extra.get("stages") or {}
        positions = ret_extra.get("positions") or []

        # Validate RetrievalDiagnostics positions against PostgreSQL
        mapping_error = False
        for pos_entry in positions:
            cid = str(pos_entry.get("chunkId") or "")
            info = corpus_idx.chunks.get(cid)
            if info is None:
                mapping_error = True
                add_anomaly(qid, task_id, trace_id, "mapping_positions", "chunk_id_missing", f"Position chunkId missing: {cid}")
            else:
                if (
                    pos_entry.get("startOffset") != info.start_offset
                    or pos_entry.get("endOffset") != info.end_offset
                    or str(pos_entry.get("docId")) != info.doc_id
                ):
                    mapping_error = True
                    add_anomaly(
                        qid,
                        task_id,
                        trace_id,
                        "mapping_positions",
                        "chunk_position_mismatch",
                        f"Position mismatch for chunk {cid}: trace=({pos_entry.get('docId')},{pos_entry.get('startOffset')},{pos_entry.get('endOffset')}) pg=({info.doc_id},{info.start_offset},{info.end_offset})",
                    )

        def map_stage_list(cand_list: List[Dict[str, Any]], stage_label: str) -> Tuple[List[Set[int]], Set[int]]:
            nonlocal mapping_error
            per_slot: List[Set[int]] = []
            union_pids: Set[int] = set()
            for cand in cand_list:
                cid = str(cand.get("chunkId") or "")
                pids, err = corpus_idx.map_chunk_to_pids(cid)
                if err:
                    mapping_error = True
                    add_anomaly(qid, task_id, trace_id, f"stage:{stage_label}", "chunk_mapping_missing", err)
                    per_slot.append(set())
                else:
                    s_pids = set(pids)
                    per_slot.append(s_pids)
                    union_pids.update(s_pids)
            return per_slot, union_pids

        stage_pids: Dict[str, Set[int]] = {}
        stage_slots: Dict[str, List[Set[int]]] = {}
        for s_name, cand_list in stages.items():
            if isinstance(cand_list, list):
                slots, u = map_stage_list(cand_list, s_name)
                stage_slots[s_name] = slots
                stage_pids[s_name] = u

        # Aggregate stage unions across round 1 and followUp (including /2, /3 multi-query suffixes)
        coarse_prefixes = (
            f"{kb_id}/vector",
            f"{kb_id}/keyword",
            f"{kb_id}/entity",
            f"followUp/{kb_id}/vector",
            f"followUp/{kb_id}/keyword",
            f"followUp/{kb_id}/entity",
        )
        coarse_union: Set[int] = set()
        fused_union: Set[int] = set()
        reranked_union: Set[int] = set()
        for k, pset in stage_pids.items():
            if any(k == pref or k.startswith(pref + "/") for pref in coarse_prefixes):
                coarse_union.update(pset)
            if k == "fused" or k.startswith("fused/") or k == "followUp/fused" or k.startswith("followUp/fused/"):
                fused_union.update(pset)
            if k == "reranked" or k.startswith("reranked/") or k == "followUp/reranked" or k.startswith("followUp/reranked/"):
                reranked_union.update(pset)
        stage_pids["coarse_union"] = coarse_union
        stage_pids["fused_union"] = fused_union
        stage_pids["reranked_union"] = reranked_union

        fu_queries = ret_extra.get("followUp") or []
        has_fu_stage = "followUp/selected" in stages
        follow_up_triggered = bool(fu_queries) or has_fu_stage
        if status == "SUCCESS" and trace_complete and bool(fu_queries) != has_fu_stage:
            add_anomaly(
                qid,
                task_id,
                trace_id,
                "follow_up",
                "follow_up_stage_mismatch",
                f"followUp queries={len(fu_queries)} vs followUp/selected present={has_fu_stage}",
                severity="warning",
            )

        final_stage_name = "followUp/selected" if has_fu_stage else "selected"
        final_slots = stage_slots.get(final_stage_name) or []
        final_union = stage_pids.get(final_stage_name) or set()

        # Verify sent citations (PROMPT.extra.sent vs SSE sources)
        ev_count = int(ret_extra.get("evidenceCount") or 0)
        sse_sources = pred.get("sources") or []
        sent_citations = prompt_extra.get("sent") if ev_count > 0 else []
        if status == "SUCCESS" and trace_complete and ev_count > 0:
            if sent_citations is None:
                mapping_error = True
                add_anomaly(qid, task_id, trace_id, "prompt", "missing_prompt_sent", "evidenceCount > 0 but PROMPT.sent is missing")
                sent_citations = []
            else:
                sse_pairs = [(str(c.get("chunkId") or ""), str(c.get("snippet") or "")) for c in sse_sources]
                sent_pairs = [(str(c.get("chunkId") or ""), str(c.get("snippet") or "")) for c in sent_citations]
                if sse_pairs != sent_pairs:
                    add_anomaly(
                        qid,
                        task_id,
                        trace_id,
                        "prompt",
                        "prompt_sources_mismatch",
                        f"PROMPT.sent count={len(sent_pairs)} differs from SSE sources count={len(sse_pairs)}",
                        severity="warning",
                    )

        sent_pids: Set[int] = set()
        for cit in (sent_citations or []):
            cid = str(cit.get("chunkId") or "")
            snip = str(cit.get("snippet") or "")
            pids, fatal_err, warn_note = corpus_idx.map_sent_citation_to_pids(cid, snip)
            if fatal_err:
                mapping_error = True
                add_anomaly(qid, task_id, trace_id, "mapping_sent", "sent_chunk_mapping_missing", fatal_err)
            if warn_note:
                add_anomaly(qid, task_id, trace_id, "mapping_sent", "snippet_alignment_fallback", warn_note, severity="warning")
            sent_pids.update(pids)

        retrieval_scorable = (
            status == "SUCCESS"
            and trace_complete
            and bool(ret_node)
            and ("stages" in ret_extra)
            and not mapping_error
        )

        # Compute per-question retrieval metrics for answerable questions
        recall_at_5 = None
        mrr_at_5 = None
        mrr_at_5_dedup = None
        complete_hit_at_5 = None
        context_recall = None
        context_complete_hit = None
        recall_at_8 = None

        top5_slots = final_slots[:5]
        top5_pids: Set[int] = set()
        for s_pids in top5_slots:
            top5_pids.update(s_pids)

        if retrieval_scorable and ds["answerable"] and gold_set:
            g_len = len(gold_set)
            recall_at_5 = len(top5_pids & gold_set) / g_len
            recall_at_8 = len(final_union & gold_set) / g_len
            complete_hit_at_5 = 1.0 if gold_set <= top5_pids else 0.0
            context_recall = len(sent_pids & gold_set) / g_len
            context_complete_hit = 1.0 if gold_set <= sent_pids else 0.0

            mrr_at_5 = 0.0
            for rank_idx, s_pids in enumerate(top5_slots, start=1):
                if s_pids & gold_set:
                    mrr_at_5 = 1.0 / rank_idx
                    break

            # Passage-deduped MRR@5 (first appearance order of unique pids across top 5 slots)
            dedup_order: List[int] = []
            seen_dedup: Set[int] = set()
            for s_pids in final_slots:
                for p in sorted(s_pids):
                    if p not in seen_dedup:
                        seen_dedup.add(p)
                        dedup_order.append(p)
            mrr_at_5_dedup = 0.0
            for r_i, p in enumerate(dedup_order[:5], start=1):
                if p in gold_set:
                    mrr_at_5_dedup = 1.0 / r_i
                    break

        q_record = {
            "qid": qid,
            "source": ds["source"],
            "question_type": ds["question_type"],
            "answerable": bool(ds["answerable"]),
            "gold_pids": gold_pids,
            "bucket": "unanswerable" if not ds["answerable"] else ("single" if len(gold_pids) == 1 else "multi"),
            "question": ds["question"],
            "status": status,
            "trace_complete": trace_complete,
            "retrieval_scorable": retrieval_scorable,
            "evidence_status": ret_extra.get("evidenceStatus"),
            "follow_up_triggered": follow_up_triggered,
            "follow_up_queries": fu_queries,
            "llm_mode": llm_extra.get("mode"),
            "citation_count": len(sent_citations or []),
            "top5_pids": sorted(top5_pids),
            "final_pids": sorted(final_union),
            "sent_pids": sorted(sent_pids),
            "stage_pids": stage_pids,
            "recall_at_5": recall_at_5,
            "mrr_at_5": mrr_at_5,
            "mrr_at_5_dedup": mrr_at_5_dedup,
            "complete_hit_at_5": complete_hit_at_5,
            "context_recall": context_recall,
            "context_complete_hit": context_complete_hit,
            "recall_at_8": recall_at_8,
        }
        q_record["loss_stage"] = diagnose_loss_stage(q_record) if ds["answerable"] else "unanswerable"
        q_evals.append(q_record)

    # Retrieval aggregation
    answerable_all = [q for q in q_evals if q["answerable"]]
    single_all = [q for q in answerable_all if q["bucket"] == "single"]
    multi_all = [q for q in answerable_all if q["bucket"] == "multi"]
    unans_all = [q for q in q_evals if not q["answerable"]]

    by_source: Dict[str, Any] = {}
    for src in sorted({q["source"] for q in answerable_all}):
        grp = [q for q in answerable_all if q["source"] == src]
        by_source[src] = compute_retrieval_group(grp, len(grp))

    by_source_and_type: Dict[str, Any] = {}
    for src, qtype in sorted({(q["source"], q["question_type"]) for q in answerable_all}):
        grp = [q for q in answerable_all if q["source"] == src and q["question_type"] == qtype]
        by_source_and_type[f"{src}/{qtype}"] = compute_retrieval_group(grp, len(grp))

    # Stage funnel over scorable answerable questions
    scorable_ans = [q for q in answerable_all if q["retrieval_scorable"]]
    funnel_defs = [
        ("1_coarse_recall (vector+keyword)", lambda q: q["stage_pids"]["coarse_union"]),
        ("2_fused", lambda q: q["stage_pids"]["fused_union"]),
        ("3_reranked", lambda q: q["stage_pids"]["reranked_union"]),
        ("4_initial_selected (pre-followUp)", lambda q: q["stage_pids"].get("selected", set())),
        ("5_final_selected (post-followUp)", lambda q: set(q["final_pids"])),
        ("6_prompt_sent (verified body)", lambda q: set(q["sent_pids"])),
    ]
    stage_funnel: Dict[str, Dict[str, Optional[float]]] = {}
    for label, fn in funnel_defs:
        if not scorable_ans:
            stage_funnel[label] = {"recall": None, "complete_hit": None}
        else:
            rec_sum = 0.0
            comp_sum = 0.0
            for q in scorable_ans:
                g = set(q["gold_pids"])
                p = fn(q)
                rec_sum += len(p & g) / len(g)
                comp_sum += 1.0 if g <= p else 0.0
            stage_funnel[label] = {
                "recall": round(rec_sum / len(scorable_ans), 4),
                "complete_hit": round(comp_sum / len(scorable_ans), 4),
            }

    # Dynamic follow-up stats
    def trigger_summary(items: List[Dict[str, Any]]) -> Dict[str, Any]:
        sc = [q for q in items if q["retrieval_scorable"]]
        trig = [q for q in sc if q["follow_up_triggered"]]
        return {
            "total": len(items),
            "scored": len(sc),
            "triggered": len(trig),
            "trigger_rate": round(len(trig) / len(sc), 4) if sc else None,
        }

    trig_ans = [q for q in scorable_ans if q["follow_up_triggered"]]
    pre_covs: List[float] = []
    post_covs: List[float] = []
    inc_to_comp_qids: List[int] = []
    ev_lost_qids: List[int] = []
    comp_to_inc_qids: List[int] = []
    cov_dec_qids: List[int] = []
    all_ans_deltas: List[float] = []

    for q in scorable_ans:
        if not q["follow_up_triggered"]:
            all_ans_deltas.append(0.0)
            continue
        g = set(q["gold_pids"])
        p_pre = q["stage_pids"].get("selected", set())
        p_post = q["stage_pids"].get("followUp/selected", set())
        pre_cov = len(p_pre & g) / len(g)
        post_cov = len(p_post & g) / len(g)
        pre_covs.append(pre_cov)
        post_covs.append(post_cov)
        all_ans_deltas.append(post_cov - pre_cov)
        if not (g <= p_pre) and (g <= p_post):
            inc_to_comp_qids.append(q["qid"])
        if (p_pre & g) - p_post:
            ev_lost_qids.append(q["qid"])
        if (g <= p_pre) and not (g <= p_post):
            comp_to_inc_qids.append(q["qid"])
        if post_cov < pre_cov:
            cov_dec_qids.append(q["qid"])

    pre_mean = round(sum(pre_covs) / len(pre_covs), 4) if pre_covs else None
    post_mean = round(sum(post_covs) / len(post_covs), 4) if post_covs else None
    delta_mean = round(post_mean - pre_mean, 4) if (pre_mean is not None and post_mean is not None) else None
    overall_delta = round(sum(all_ans_deltas) / len(all_ans_deltas), 4) if all_ans_deltas else None

    # Backend log window scan
    log_scan = scan_backend_log_windows(config)

    # Unanswerable summary
    unans_scorable = [q for q in unans_all if q["retrieval_scorable"]]
    unans_ev_counts = Counter(str(q["evidence_status"] or "MISSING") for q in unans_scorable)

    # Failure distribution & typical cases
    loss_dist = Counter(q["loss_stage"] for q in answerable_all)
    non_complete = [q for q in answerable_all if q["loss_stage"] != "none_complete"]
    # Pick diverse typical cases across loss stages and sources
    by_stage: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for q in non_complete:
        by_stage[q["loss_stage"]].append(q)
    typical_cases: List[Dict[str, Any]] = []
    seen_case_qids: Set[int] = set()
    # Up to 2 per stage, prioritizing diverse sources
    for stage_key in sorted(by_stage.keys()):
        picked_sources: Set[str] = set()
        candidates = sorted(by_stage[stage_key], key=lambda x: (x["recall_at_5"] or 0.0, x["qid"]))
        for c in candidates:
            if len([x for x in typical_cases if x["loss_stage"] == stage_key]) >= 2:
                break
            if c["source"] not in picked_sources or len(candidates) <= 2:
                picked_sources.add(c["source"])
                seen_case_qids.add(c["qid"])
                typical_cases.append(
                    {
                        "qid": c["qid"],
                        "source": c["source"],
                        "question_type": c["question_type"],
                        "loss_stage": c["loss_stage"],
                        "question": c["question"],
                        "gold_pids": c["gold_pids"],
                        "top5_pids": c["top5_pids"],
                        "sent_pids": c["sent_pids"],
                        "follow_up_queries": c["follow_up_queries"],
                        "recall_at_5": c["recall_at_5"] if c["recall_at_5"] is not None else 0.0,
                        "context_recall": c["context_recall"] if c["context_recall"] is not None else 0.0,
                    }
                )
        for c in candidates:
            if len([x for x in typical_cases if x["loss_stage"] == stage_key]) >= 2:
                break
            if c["qid"] not in seen_case_qids:
                seen_case_qids.add(c["qid"])
                typical_cases.append(
                    {
                        "qid": c["qid"],
                        "source": c["source"],
                        "question_type": c["question_type"],
                        "loss_stage": c["loss_stage"],
                        "question": c["question"],
                        "gold_pids": c["gold_pids"],
                        "top5_pids": c["top5_pids"],
                        "sent_pids": c["sent_pids"],
                        "follow_up_queries": c["follow_up_queries"],
                        "recall_at_5": c["recall_at_5"] if c["recall_at_5"] is not None else 0.0,
                        "context_recall": c["context_recall"] if c["context_recall"] is not None else 0.0,
                    }
                )

    total_q = len(q_evals)
    succ_q = sum(1 for q in q_evals if q["status"] == "SUCCESS")
    tr_comp_q = sum(1 for q in q_evals if q["trace_complete"])

    metrics = {
        "run_id": config.get("run_id") or run_dir.name,
        "total_questions_evaluated": total_q,
        "retrieval": {
            "all_answerable": compute_retrieval_group(answerable_all, len(answerable_all)),
            "single_evidence": compute_retrieval_group(single_all, len(single_all)),
            "multi_evidence": compute_retrieval_group(multi_all, len(multi_all)),
            "by_source": by_source,
            "by_source_and_type": by_source_and_type,
        },
        "stage_funnel": stage_funnel,
        "follow_up": {
            "note": "Measured from within-request stage snapshots (selected vs followUp/selected); not a causal A/B proof.",
            "all_scored": trigger_summary(q_evals),
            "answerable": trigger_summary(answerable_all),
            "single": trigger_summary(single_all),
            "multi": trigger_summary(multi_all),
            "unanswerable": trigger_summary(unans_all),
            "triggered_answerable_delta": {
                "count": len(trig_ans),
                "pre_coverage_mean": pre_mean,
                "post_coverage_mean": post_mean,
                "coverage_delta": delta_mean,
                "incomplete_to_complete_count": len(inc_to_comp_qids),
                "incomplete_to_complete_qids": inc_to_comp_qids,
                "evidence_lost_count": len(ev_lost_qids),
                "evidence_lost_qids": ev_lost_qids,
                "complete_to_incomplete_count": len(comp_to_inc_qids),
                "complete_to_incomplete_qids": comp_to_inc_qids,
                "coverage_decreased_count": len(cov_dec_qids),
                "coverage_decreased_qids": cov_dec_qids,
            },
            "overall_answerable_coverage_delta": overall_delta,
        },
        "performance": {
            "total_questions": total_q,
            "request_success_count": succ_q,
            "request_success_rate": round(succ_q / total_q, 4) if total_q else None,
            "trace_complete_count": tr_comp_q,
            "trace_complete_rate": round(tr_comp_q / total_q, 4) if total_q else None,
            "client_ttft_ms": summarize_numbers(client_ttfts),
            "server_ttft_ms": summarize_numbers(server_ttfts),
            "client_latency_ms": summarize_numbers(client_lats),
            "server_duration_ms": summarize_numbers(server_durs),
            "avg_model_calls": None,
            "avg_model_calls_status": "missing_not_recorded_by_backend",
            "error_counts": dict(error_counts),
            "degradation_counts": {
                "jev_sufficiency_unchecked": jev_unchecked_count,
                "empty_retrieval_direct_fallback": empty_direct_count,
                "jev_fallback_to_rerank_logs": log_scan["counts"]["jev_fallback_to_rerank"],
                "rerank_fallback_to_rrf_logs": log_scan["counts"]["rerank_fallback_to_rrf"],
                "jev_sufficiency_unavailable_logs": log_scan["counts"]["jev_sufficiency_unavailable"],
                "supplemental_query_unavailable_logs": log_scan["counts"]["supplemental_query_unavailable"],
                "http_429_logs": log_scan["counts"]["http_429_mentions"],
                "rag_task_failed_logs": log_scan["counts"]["rag_task_failed_logs"],
            },
            "log_scan": log_scan,
        },
        "unanswerable": {
            "count": len(unans_all),
            "succeeded": sum(1 for q in unans_all if q["status"] == "SUCCESS"),
            "scorable": len(unans_scorable),
            "evidence_status_counts": dict(unans_ev_counts),
            "follow_up_triggered_count": sum(1 for q in unans_scorable if q["follow_up_triggered"]),
            "empty_retrieval_direct_fallback_count": sum(
                1 for q in unans_scorable if q["llm_mode"] == "direct"
            ),
            "avg_citation_count": round(
                sum(q["citation_count"] for q in unans_scorable) / len(unans_scorable), 2
            )
            if unans_scorable
            else None,
            "judge_status": "pending_offline_judge",
        },
        "failure_loss_stage_distribution": dict(sorted(loss_dist.items())),
        "typical_failure_cases": typical_cases,
    }

    # Reconcile failures.jsonl idempotently while keeping all runtime records
    all_failures = existing_failures + scoring_anomalies
    tmp_fail = fail_path.with_suffix(".tmp")
    with tmp_fail.open("w", encoding="utf-8") as f:
        for rec in all_failures:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    os.replace(tmp_fail, fail_path)

    tmp_metrics = (run_dir / "metrics.json").with_suffix(".tmp")
    tmp_metrics.write_text(json.dumps(metrics, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_metrics, run_dir / "metrics.json")

    report_md = build_markdown_report(run_dir, config, metrics, q_evals)
    tmp_report = (run_dir / "report.md").with_suffix(".tmp")
    tmp_report.write_text(report_md, encoding="utf-8")
    os.replace(tmp_report, run_dir / "report.md")

    print(
        f"Scored {total_q} questions (answerable scorable={metrics['retrieval']['all_answerable']['scored_questions']}/{len(answerable_all)}): "
        f"Recall@5={metrics['retrieval']['all_answerable']['recall_at_5']}, "
        f"MRR@5={metrics['retrieval']['all_answerable']['mrr_at_5']}, "
        f"Complete@5={metrics['retrieval']['all_answerable']['complete_hit_at_5']}, "
        f"ContextRecall={metrics['retrieval']['all_answerable']['context_recall']}, "
        f"failures_recorded={len(all_failures)}",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
