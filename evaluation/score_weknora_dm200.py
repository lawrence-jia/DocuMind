#!/usr/bin/env python3
"""Score WeKnora DM200 evaluation outputs with the exact same metrics and rules as score_dm200.py."""
from __future__ import annotations

import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
from dataclasses import dataclass
import json
import os
import re
import sqlite3
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from prepare_dm200 import DATA, LOCK, require  # noqa: E402
from prepare_weknora_dm200 import wk_sql  # noqa: E402
from score_dm200 import (  # noqa: E402
    HEADER_ONLY_RE,
    PassageSpan,
    compute_retrieval_group,
    dec4,
    ms_str,
    pct,
    read_all_jsonl,
    read_dataset,
    read_jsonl_latest_by_qid,
    summarize_numbers,
)


@dataclass(frozen=True)
class WKChunkInfo:
    chunk_id: str
    knowledge_id: str
    doc_name: str
    chunk_index: int
    start_at: int
    end_at: int
    content: str


class WeKnoraCorpusIndex:
    """Map WeKnora chunks, references, and tool outputs back to DM200 Passage IDs without header-only false positives."""

    def __init__(self, kb_id: str) -> None:
        self.kb_id = kb_id
        self.doc_texts: Dict[str, str] = {}
        self.doc_spans: Dict[str, List[PassageSpan]] = {}
        self.doc_starts: Dict[str, List[int]] = {}
        self.passage_meta: Dict[int, PassageSpan] = {}
        self.passage_bodies: Dict[int, str] = {}
        self.doc_norm_texts: Dict[str, str] = {}
        self.chunks: Dict[str, WKChunkInfo] = {}
        self.knowledge_to_doc: Dict[str, str] = {}
        self._chunk_pid_cache: Dict[str, Tuple[List[int], Optional[str], Optional[str]]] = {}
        self._load_sqlite_passages()
        self._load_wk_chunks()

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

    def _load_wk_chunks(self) -> None:
        raw_docs = wk_sql(
            f"""
            SELECT json_build_array(id, coalesce(nullif(file_name, ''), title))
            FROM knowledges
            WHERE knowledge_base_id='{self.kb_id}' AND deleted_at IS NULL;
            """
        )
        for line in raw_docs.splitlines():
            if not line.strip():
                continue
            kid, dname = json.loads(line)
            self.knowledge_to_doc[str(kid)] = str(dname)

        raw = wk_sql(
            f"""
            SELECT json_build_array(
                c.id, c.knowledge_id, coalesce(nullif(k.file_name, ''), k.title),
                c.chunk_index, c.start_at, c.end_at, c.content
            )
            FROM chunks c
            JOIN knowledges k ON k.id = c.knowledge_id
            WHERE c.knowledge_base_id='{self.kb_id}'
              AND c.deleted_at IS NULL
              AND c.is_enabled = true
              AND k.deleted_at IS NULL
            ORDER BY coalesce(nullif(k.file_name, ''), k.title), c.chunk_index;
            """
        )
        for line in raw.splitlines():
            if not line.strip():
                continue
            cid, kid, dname, cidx, sa, ea, content = json.loads(line)
            self.chunks[str(cid)] = WKChunkInfo(
                chunk_id=str(cid),
                knowledge_id=str(kid),
                doc_name=str(dname),
                chunk_index=int(cidx),
                start_at=int(sa),
                end_at=int(ea),
                content=str(content),
            )
        require(len(self.chunks) > 0, f"No WeKnora chunks loaded for KB {self.kb_id}")

    def map_span_to_pids(self, doc_name: str, span_start: int, span_end: int) -> List[int]:
        if span_end <= span_start or doc_name not in self.doc_spans:
            return []
        spans = self.doc_spans[doc_name]
        starts = self.doc_starts[doc_name]
        text = self.doc_texts[doc_name]
        hi = bisect_right(starts, span_end - 1)
        matched: List[int] = []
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

    def _resolve_doc_name(self, chunk_id: str, knowledge_id: str, title_or_fname: str) -> Optional[str]:
        if chunk_id and chunk_id in self.chunks:
            dn = self.chunks[chunk_id].doc_name
            if dn in self.doc_texts:
                return dn
        if knowledge_id and knowledge_id in self.knowledge_to_doc:
            dn = self.knowledge_to_doc[knowledge_id]
            if dn in self.doc_texts:
                return dn
        if title_or_fname:
            if title_or_fname in self.doc_texts:
                return title_or_fname
            cand = title_or_fname if title_or_fname.endswith(".md") else f"{title_or_fname}.md"
            if cand in self.doc_texts:
                return cand
        return None

    def _map_text_in_doc(
        self, doc_name: str, text: str, hint_start: Optional[int] = None, hint_end: Optional[int] = None
    ) -> Tuple[List[int], Optional[str], str]:
        """Map chunk/reference text strictly via passage body spans inside doc_name (ignoring header-only lines)."""
        cleaned = text.replace("\x00", "").replace("\ufeff", "").replace("\r\n", "\n")
        if not cleaned.strip():
            return [], None, "empty"

        doc_full = self.doc_texts[doc_name]

        # 1. Exact hint slice (if start_at/end_at match character offsets directly)
        if hint_start is not None and hint_end is not None and 0 <= hint_start < hint_end <= len(doc_full):
            sliced = doc_full[hint_start:hint_end]
            if sliced == cleaned or sliced.strip() == cleaned.strip():
                return self.map_span_to_pids(doc_name, hint_start, hint_end), None, "exact_offset"

        # 2. Direct substring search in doc_full
        for probe in (cleaned, cleaned.strip()):
            if len(probe) >= 12:
                pos = doc_full.find(probe)
                if pos >= 0:
                    return self.map_span_to_pids(doc_name, pos, pos + len(probe)), None, "exact_substring"

        # 3. Strip leading/trailing header-only lines or ellipses, search longest contiguous body blocks
        non_header_lines = [
            ln.strip()
            for ln in cleaned.splitlines()
            if ln.strip() and ln.strip() != "..." and not HEADER_ONLY_RE.match(ln.strip())
        ]
        if not non_header_lines:
            return [], None, "header_only"

        # Group consecutive non-header lines and match each block inside doc_full (after approximate hint if given)
        matched_pids: List[int] = []
        seen: Set[int] = set()
        search_from = max(0, (hint_start or 0) - 2000) if hint_start is not None else 0

        # Try multi-line block first, then individual substantial lines (>= 20 chars)
        blocks: List[str] = []
        cur_blk: List[str] = []
        for raw_ln in cleaned.splitlines():
            st = raw_ln.strip()
            if not st or st == "..." or HEADER_ONLY_RE.match(st):
                if cur_blk:
                    blocks.append("\n".join(cur_blk))
                    cur_blk = []
            else:
                cur_blk.append(raw_ln)
        if cur_blk:
            blocks.append("\n".join(cur_blk))

        any_exact_block = False
        for blk in blocks:
            cand = blk.strip()
            if len(cand) < 12:
                continue
            pos = doc_full.find(cand, search_from)
            if pos < 0 and search_from > 0:
                pos = doc_full.find(cand)
            if pos >= 0:
                any_exact_block = True
                for pid in self.map_span_to_pids(doc_name, pos, pos + len(cand)):
                    if pid not in seen:
                        seen.add(pid)
                        matched_pids.append(pid)

        if any_exact_block and matched_pids:
            return matched_pids, None, "block_substring"

        # 4. Whitespace-normalized fallback against spans in this document only (strictly non-header lines)
        spans = self.doc_spans[doc_name]
        # Narrow candidate spans using Passage header numbers only as a hint, then verify body text!
        hinted_pids = [int(m.group(1)) for m in re.finditer(r"##\s+Passage\s+(\d+)\b", cleaned)]
        cand_spans: List[PassageSpan] = []
        if hinted_pids:
            hint_idx_set: Set[int] = set()
            pid_to_idx = {sp.pid: i for i, sp in enumerate(spans)}
            for hp in hinted_pids:
                if hp in pid_to_idx:
                    idx = pid_to_idx[hp]
                    for j in range(max(0, idx - 2), min(len(spans), idx + 3)):
                        hint_idx_set.add(j)
            cand_spans = [spans[j] for j in sorted(hint_idx_set)]
        if not cand_spans:
            cand_spans = spans

        for ln in non_header_lines:
            norm_ln = re.sub(r"\s+", " ", ln).strip()
            if len(norm_ln) < 16:
                continue
            for sp in cand_spans:
                norm_body = re.sub(r"\s+", " ", self.passage_bodies[sp.pid]).strip()
                if norm_ln in norm_body:
                    if sp.pid not in seen:
                        seen.add(sp.pid)
                        matched_pids.append(sp.pid)

        if matched_pids:
            return matched_pids, None, "normalized_body"

        return [], f"unmapped_content:doc={doc_name}:len={len(cleaned)}", "unmapped"

    def map_chunk_id(self, chunk_id: str) -> Tuple[List[int], Optional[str], str]:
        if chunk_id in self._chunk_pid_cache:
            return self._chunk_pid_cache[chunk_id]
        info = self.chunks.get(chunk_id)
        if info is None:
            res = ([], f"chunk_id_missing:{chunk_id}", "missing")
            self._chunk_pid_cache[chunk_id] = res
            return res
        pids, err, method = self._map_text_in_doc(
            info.doc_name, info.content, hint_start=info.start_at, hint_end=info.end_at
        )
        res = (pids, err, method)
        self._chunk_pid_cache[chunk_id] = res
        return res

    def map_reference(self, ref: Dict[str, Any]) -> Tuple[List[int], Optional[str], str]:
        cid = str(ref.get("id") or ref.get("chunk_id") or "")
        kid = str(ref.get("knowledge_id") or "")
        tfname = str(ref.get("knowledge_filename") or ref.get("knowledge_title") or "")
        content = str(ref.get("content") or "")

        doc_name = self._resolve_doc_name(cid, kid, tfname)
        if doc_name is None:
            return [], f"doc_unresolvable:cid={cid}:kid={kid}:title={tfname}", "doc_missing"

        hint_start = None
        hint_end = None
        if cid in self.chunks:
            hint_start = self.chunks[cid].start_at
            hint_end = self.chunks[cid].end_at
        elif isinstance(ref.get("start_at"), int) and isinstance(ref.get("end_at"), int):
            hint_start = ref["start_at"]
            hint_end = ref["end_at"]

        if content.strip():
            pids, err, method = self._map_text_in_doc(doc_name, content, hint_start=hint_start, hint_end=hint_end)
            if pids or method in ("empty", "header_only"):
                return pids, err, method
            # If ref content was truncated/modified slightly, try chunk content ONLY if cid exists and chunk overlaps
            if cid in self.chunks and len(content.strip()) < 20:
                return [], None, "short_content"
            return [], err, method

        if cid in self.chunks:
            return self.map_chunk_id(cid)
        return [], None, "empty"


def compute_rank_metrics(slots: List[Set[int]], gold_set: Set[int], context_pids: Set[int]) -> Dict[str, float]:
    g_len = len(gold_set)
    top5 = slots[:5]
    top5_pids: Set[int] = set()
    for s in top5:
        top5_pids.update(s)

    final_union: Set[int] = set()
    for s in slots:
        final_union.update(s)

    recall_at_5 = len(top5_pids & gold_set) / g_len
    recall_at_8 = len((set().union(*slots[:8]) if slots else set()) & gold_set) / g_len
    recall_all = len(final_union & gold_set) / g_len
    complete_hit_at_5 = 1.0 if gold_set <= top5_pids else 0.0
    context_recall = len(context_pids & gold_set) / g_len
    context_complete_hit = 1.0 if gold_set <= context_pids else 0.0

    mrr_at_5 = 0.0
    for r_i, s in enumerate(top5, start=1):
        if s & gold_set:
            mrr_at_5 = 1.0 / r_i
            break

    dedup_order: List[int] = []
    seen: Set[int] = set()
    for s in slots:
        for p in sorted(s):
            if p not in seen:
                seen.add(p)
                dedup_order.append(p)
    mrr_at_5_dedup = 0.0
    for r_i, p in enumerate(dedup_order[:5], start=1):
        if p in gold_set:
            mrr_at_5_dedup = 1.0 / r_i
            break

    return {
        "recall_at_5": recall_at_5,
        "mrr_at_5": mrr_at_5,
        "mrr_at_5_dedup": mrr_at_5_dedup,
        "complete_hit_at_5": complete_hit_at_5,
        "context_recall": context_recall,
        "context_complete_hit": context_complete_hit,
        "recall_at_8": recall_at_8,
        "recall_all": recall_all,
    }


def extract_tool_retrieved_refs(trace: Dict[str, Any]) -> Tuple[List[Dict[str, Any]], Dict[str, int]]:
    refs: List[Dict[str, Any]] = []
    counts = Counter({"tool_calls": 0, "search_knowledge": 0, "read_document": 0, "other_tools": 0})
    tcalls = trace.get("tool_calls") or []
    tresults = trace.get("tool_results") or []

    # WeKnora emits two tool_call SSE events per call (stub + full args); deduplicate by tool_call_id.
    dedup_tcalls: List[Dict[str, Any]] = []
    seen_call_keys: Set[Any] = set()
    for idx, tc in enumerate(tcalls):
        if not isinstance(tc, dict):
            continue
        data = tc.get("data") or {}
        tcid = (data.get("tool_call_id") if isinstance(data, dict) else None) or tc.get("tool_call_id")
        key = ("id", str(tcid)) if tcid else ("idx", idx)
        if key in seen_call_keys:
            continue
        seen_call_keys.add(key)
        dedup_tcalls.append(tc)

    counts["tool_calls"] = len(dedup_tcalls)
    for tc in dedup_tcalls:
        name = str(tc.get("tool_name") or "").lower()
        if "search_knowledge" in name:
            counts["search_knowledge"] += 1
        elif "read_document" in name:
            counts["read_document"] += 1
        else:
            counts["other_tools"] += 1

    raw_refs: List[Dict[str, Any]] = []
    for tr in tresults:
        data = tr.get("data") or {}
        if not isinstance(data, dict):
            continue
        dtype = data.get("display_type")
        if dtype == "search_results":
            for r in data.get("results") or []:
                if isinstance(r, dict):
                    raw_refs.append(r)
        elif dtype == "knowledge_chunks_list":
            kid = str(data.get("knowledge_id") or "")
            ktitle = str(data.get("knowledge_title") or "")
            chunks_list = data.get("chunks") or []
            if isinstance(chunks_list, list) and chunks_list:
                for ch in chunks_list:
                    if isinstance(ch, dict):
                        raw_refs.append(
                            {
                                "chunk_id": ch.get("id") or ch.get("chunk_id"),
                                "knowledge_id": kid,
                                "knowledge_title": ktitle,
                                "content": ch.get("content") or "",
                            }
                        )
            else:
                for cid in data.get("chunk_ids") or []:
                    raw_refs.append({"chunk_id": str(cid), "knowledge_id": kid, "knowledge_title": ktitle})

    # Deduplicate tool-returned chunks in first-seen order
    seen_chunk_keys: Set[Any] = set()
    for r in raw_refs:
        cid = str(r.get("id") or r.get("chunk_id") or "").strip()
        if cid:
            ckey: Any = ("cid", cid)
        else:
            ckey = ("txt", str(r.get("knowledge_id") or ""), str(r.get("content") or "")[:200])
        if ckey in seen_chunk_keys:
            continue
        seen_chunk_keys.add(ckey)
        refs.append(r)
    return refs, dict(counts)


def build_report(run_dir: Path, config: Dict[str, Any], metrics: Dict[str, Any], q_evals: List[Dict[str, Any]]) -> str:
    mode = str(config.get("mode") or "unknown")
    ov = metrics["retrieval"]["all_answerable"]
    sg = metrics["retrieval"]["single_evidence"]
    mt = metrics["retrieval"]["multi_evidence"]
    pf = metrics["performance"]
    ua = metrics["unanswerable"]
    lines: List[str] = []

    lines.append(f"# WeKnora DM200 检索质量测评报告（`{mode}`）")
    lines.append("")
    lines.append("## 一、实验配置")
    lines.append("")
    lines.append("| 项目 | 配置 |")
    lines.append("|---|---|")
    lines.append(f"| 运行时间 | `{config.get('started_at')}` ~ `{config.get('updated_at')}` |")
    kb = config.get("knowledge_base") or {}
    kb_st = kb.get("stats") or {}
    lines.append(
        f"| 知识库 | `{kb.get('name')}` (`{kb.get('id')}`)，{kb_st.get('completed_docs')} 文件 / {kb_st.get('chunk_count', 0):,} 分块 / {kb_st.get('embedding_count', 0):,} 向量 |"
    )
    lines.append(f"| 分块策略 | `{json.dumps(kb.get('chunking_config') or {}, ensure_ascii=False)}` |")
    m = config.get("models") or {}
    lines.append(
        f"| 模型配置 | Embedding `{m.get('embedding', {}).get('name')}` · Reranker `{m.get('rerank', {}).get('name')}` · Chat `{m.get('chat', {}).get('name')}` |"
    )
    ag = config.get("agent") or {}
    acfg = ag.get("config") or {}
    ex = config.get("execution") or {}
    lines.append(
        f"| 运行模式 | Agent `{ag.get('id')}` (`agent_mode={acfg.get('agent_mode')}`) · 并发 `{ex.get('concurrency')}` · 联网检索 `关闭` · `embedding_top_k={acfg.get('embedding_top_k')}` · `rerank_top_k={acfg.get('rerank_top_k')}` |"
    )
    mp = metrics["chunk_mapping"]
    ev_src = str(metrics.get("evidence_source") or "knowledge_references")
    lines.append(f"| 主证据口径 | `{ev_src}`（平均送入上下文分块 `{metrics.get('avg_context_chunks')}` 个） |")
    lines.append(
        f"| 分块映射校验 | 已映射分块 `{mp['mapped_refs']}` · 仅标题忽略 `{mp['header_only_refs']}` · 失败/无法映射 `{mp['unmapped_refs']}` · 方法分布 `{mp['method_counts']}` |"
    )
    lines.append("")

    if ev_src == "tool_results":
        lines.append("## 二、总体检索质量指标（可回答题 · `tool_results` 去重序列 / 并集；注：WeKnora `agent-chat` 架构不回填 `knowledge_references`）")
    else:
        lines.append("## 二、总体检索质量指标（可回答题 · 最终 `knowledge_references`）")
    lines.append("")
    lines.append("| 题目分组 | 总题数 | 有效计分 | 缺失/排除 | Recall@5 | MRR@5 | Complete Hit@5 | Context Recall |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
    for label, g in [("单证据题", sg), ("多证据题", mt), ("全部可回答题", ov)]:
        lines.append(
            f"| {label} | {g['total_questions']} | {g['scored_questions']} | {g['excluded_count']} | "
            f"{pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
        )
    lines.append("")

    if metrics.get("tool_retrieval"):
        tr = metrics["tool_retrieval"]
        lines.append("## 二（附）、Smart Reasoning Agent 工具行为统计（`tool_calls` 按 `tool_call_id` 去重）")
        lines.append("")
        lines.append(
            f"- 平均每题有效工具调用次数：`{tr['avg_tool_calls']}`（`search_knowledge` `{tr['avg_search_calls']}` · `read_document` `{tr['avg_read_doc_calls']}` · 平均 `agent_steps` `{tr['avg_agent_steps']}` · 平均上下文分块 `{tr.get('avg_context_chunks')}`）"
        )
        t_ov = tr["all_answerable"]
        t_sg = tr["single_evidence"]
        t_mt = tr["multi_evidence"]
        lines.append("")
        lines.append("| 题目分组 | 有效计分 | Tool Top-5 Recall | Tool Top-5 MRR | Tool Top-5 Complete | Tool Union Recall (Context) |")
        lines.append("|---|---:|---:|---:|---:|---:|")
        for label, g in [("单证据题", t_sg), ("多证据题", t_mt), ("全部可回答题", t_ov)]:
            lines.append(
                f"| {label} | {g['scored_questions']} | {pct(g['recall_at_5'])} | {dec4(g['mrr_at_5'])} | {pct(g['complete_hit_at_5'])} | {pct(g['context_recall'])} |"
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

    lines.append("## 五、性能与可靠性")
    lines.append("")
    lines.append("| 指标 | 结果 |")
    lines.append("|---|---:|")
    lines.append(f"| 请求成功率 | {pf['request_success_count']} / {pf['total_questions']} ({pct(pf['request_success_rate'])}) |")
    lines.append(f"| 首字延迟 P50 / P95（客户端 SSE） | {ms_str(pf['client_ttft_ms']['p50'])} / {ms_str(pf['client_ttft_ms']['p95'])} |")
    lines.append(f"| 完整回答耗时 P50 / P95（客户端） | {ms_str(pf['client_latency_ms']['p50'])} / {ms_str(pf['client_latency_ms']['p95'])} |")
    ec = pf["error_counts"]
    lines.append(f"| 失败分类 | `{json.dumps(ec, ensure_ascii=False)}` |")
    lines.append("")

    lines.append("## 六、20 道无答案题概况（待离线 Judge 评判）")
    lines.append("")
    lines.append(
        f"20 道无答案题中请求成功 {ua['succeeded']}/{ua['count']} 题，平均附带 `knowledge_references` {ua['avg_citation_count']} 条，平均检索送入上下文分块 {ua.get('avg_context_chunks')} 条，完整回答保存在 `predictions.jsonl`。"
    )
    lines.append("")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description="Score WeKnora DM200 predictions & traces.")
    parser.add_argument("--run-dir", required=True, help="WeKnora run directory")
    args = parser.parse_args()
    run_dir = Path(args.run_dir).resolve()
    cfg_path = run_dir / "config.json"
    pred_path = run_dir / "predictions.jsonl"
    trace_path = run_dir / "traces.jsonl"
    fail_path = run_dir / "failures.jsonl"

    require(cfg_path.exists() and pred_path.exists() and trace_path.exists(), f"Missing run files in {run_dir}")
    config = json.loads(cfg_path.read_text(encoding="utf-8"))
    kb_id = str((config.get("knowledge_base") or {}).get("id") or "")
    require(bool(kb_id), "Missing knowledge_base.id in config.json")

    dataset = read_dataset()
    preds = read_jsonl_latest_by_qid(pred_path)
    traces = read_jsonl_latest_by_qid(trace_path)
    wk_index = WeKnoraCorpusIndex(kb_id)

    existing_failures = [f for f in read_all_jsonl(fail_path) if f.get("source_tool") != "score_weknora_dm200"]
    scoring_anomalies: List[Dict[str, Any]] = []
    method_counts: Counter = Counter()
    mapped_refs = 0
    unmapped_refs = 0
    header_only_refs = 0

    def add_anomaly(qid: int, sid: Optional[str], stage: str, ftype: str, msg: str, severity: str = "error") -> None:
        scoring_anomalies.append(
            {
                "qid": qid,
                "session_id": sid,
                "stage": stage,
                "failure_type": ftype,
                "severity": severity,
                "error_message": msg,
                "source_tool": "score_weknora_dm200",
            }
        )

    q_evals: List[Dict[str, Any]] = []
    client_ttfts: List[float] = []
    client_lats: List[float] = []
    error_counts: Counter = Counter()

    mode = str(config.get("mode") or "")
    evidence_source = "tool_results" if mode == "smart-reasoning" else "knowledge_references"

    for qid in sorted(preds.keys()):
        pred = preds[qid]
        ds = dataset[qid]
        tr = traces.get(qid) or {}
        sid = pred.get("session_id")
        status = str(pred.get("status") or "FAILED")
        gold_pids = [int(p) for p in (ds.get("pids") or [])]
        gold_set = set(gold_pids)

        if status == "SUCCESS":
            if pred.get("client_ttft_ms") is not None:
                client_ttfts.append(float(pred["client_ttft_ms"]))
            if pred.get("client_latency_ms") is not None:
                client_lats.append(float(pred["client_latency_ms"]))
        else:
            cat = str(pred.get("failure_category") or "other")
            error_counts[cat] += 1

        refs = pred.get("sources") or []
        tool_refs, tool_counts = extract_tool_retrieved_refs(tr)
        mapping_error = False

        ref_slots: List[Set[int]] = []
        final_pids: Set[int] = set()
        tool_slots: List[Set[int]] = []
        tool_union: Set[int] = set()

        if mode == "smart-reasoning":
            # In WeKnora agent-chat (smart-reasoning), all retrieved chunks live in tool_results (search_knowledge + read_document)
            for tref in tool_refs:
                pids, err, method = wk_index.map_reference(tref)
                method_counts[method] += 1
                if method == "header_only":
                    header_only_refs += 1
                if err:
                    unmapped_refs += 1
                    mapping_error = True
                    add_anomaly(qid, sid, "mapping_tool_ref", "tool_ref_mapping_failed", err)
                    tool_slots.append(set())
                else:
                    if pids:
                        mapped_refs += 1
                    pset = set(pids)
                    tool_slots.append(pset)
                    tool_union.update(pset)
            primary_slots = tool_slots
            primary_union = tool_union
            context_chunk_count = len(tool_refs)
        else:
            for ref in refs:
                if not isinstance(ref, dict):
                    continue
                pids, err, method = wk_index.map_reference(ref)
                method_counts[method] += 1
                if method == "header_only":
                    header_only_refs += 1
                if err:
                    unmapped_refs += 1
                    mapping_error = True
                    add_anomaly(qid, sid, "mapping_ref", "ref_mapping_failed", err)
                    ref_slots.append(set())
                else:
                    if pids:
                        mapped_refs += 1
                    pset = set(pids)
                    ref_slots.append(pset)
                    final_pids.update(pset)
            primary_slots = ref_slots
            primary_union = final_pids
            context_chunk_count = len(refs)

        retrieval_scorable = status == "SUCCESS" and not bool(pred.get("web_search_invoked")) and not mapping_error

        base_m: Dict[str, Optional[float]] = {
            "recall_at_5": None,
            "mrr_at_5": None,
            "mrr_at_5_dedup": None,
            "complete_hit_at_5": None,
            "context_recall": None,
            "context_complete_hit": None,
            "recall_at_8": None,
        }
        tool_m: Dict[str, Optional[float]] = dict(base_m)

        if retrieval_scorable and ds["answerable"] and gold_set:
            base_m = compute_rank_metrics(primary_slots, gold_set, primary_union)
            if mode == "smart-reasoning":
                tool_m = dict(base_m)

        top5_pids: Set[int] = set()
        for sp in primary_slots[:5]:
            top5_pids.update(sp)

        q_rec: Dict[str, Any] = {
            "qid": qid,
            "source": ds["source"],
            "question_type": ds["question_type"],
            "answerable": bool(ds["answerable"]),
            "gold_pids": gold_pids,
            "bucket": "unanswerable" if not ds["answerable"] else ("single" if len(gold_pids) == 1 else "multi"),
            "status": status,
            "retrieval_scorable": retrieval_scorable,
            "citation_count": len(refs),
            "context_chunk_count": context_chunk_count,
            "top5_pids": sorted(top5_pids),
            "final_pids": sorted(primary_union),
            "tool_union_pids": sorted(tool_union),
            "tool_counts": tool_counts,
            "agent_step_count": len(tr.get("agent_steps") or []),
            "recall_at_5": base_m["recall_at_5"],
            "mrr_at_5": base_m["mrr_at_5"],
            "mrr_at_5_dedup": base_m["mrr_at_5_dedup"],
            "complete_hit_at_5": base_m["complete_hit_at_5"],
            "context_recall": base_m["context_recall"],
            "context_complete_hit": base_m["context_complete_hit"],
            "recall_at_8": base_m["recall_at_8"],
            "tool_recall_at_5": tool_m["recall_at_5"],
            "tool_mrr_at_5": tool_m["mrr_at_5"],
            "tool_mrr_at_5_dedup": tool_m["mrr_at_5_dedup"],
            "tool_complete_hit_at_5": tool_m["complete_hit_at_5"],
            "tool_context_recall": tool_m["context_recall"],
            "tool_context_complete_hit": tool_m["context_complete_hit"],
            "tool_recall_at_8": tool_m["recall_at_8"],
            "client_ttft_ms": pred.get("client_ttft_ms"),
            "client_latency_ms": pred.get("client_latency_ms"),
        }
        q_evals.append(q_rec)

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

    sc_all = [q for q in q_evals if q["retrieval_scorable"]]
    n_sc = len(sc_all)
    avg_context_chunks = round(sum(q["context_chunk_count"] for q in sc_all) / n_sc, 2) if n_sc else 0.0

    tool_retrieval_summary: Optional[Dict[str, Any]] = None
    if mode == "smart-reasoning":
        def remap_tool(items: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
            out: List[Dict[str, Any]] = []
            for q in items:
                c = dict(q)
                c["recall_at_5"] = q["tool_recall_at_5"]
                c["mrr_at_5"] = q["tool_mrr_at_5"]
                c["mrr_at_5_dedup"] = q["tool_mrr_at_5_dedup"]
                c["complete_hit_at_5"] = q["tool_complete_hit_at_5"]
                c["context_recall"] = q["tool_context_recall"]
                c["context_complete_hit"] = q["tool_context_complete_hit"]
                c["recall_at_8"] = q["tool_recall_at_8"]
                out.append(c)
            return out

        tool_retrieval_summary = {
            "avg_tool_calls": round(sum(q["tool_counts"]["tool_calls"] for q in sc_all) / n_sc, 2) if n_sc else 0.0,
            "avg_search_calls": round(sum(q["tool_counts"]["search_knowledge"] for q in sc_all) / n_sc, 2) if n_sc else 0.0,
            "avg_read_doc_calls": round(sum(q["tool_counts"]["read_document"] for q in sc_all) / n_sc, 2) if n_sc else 0.0,
            "avg_agent_steps": round(sum(q["agent_step_count"] for q in sc_all) / n_sc, 2) if n_sc else 0.0,
            "avg_context_chunks": avg_context_chunks,
            "all_answerable": compute_retrieval_group(remap_tool(answerable_all), len(answerable_all)),
            "single_evidence": compute_retrieval_group(remap_tool(single_all), len(single_all)),
            "multi_evidence": compute_retrieval_group(remap_tool(multi_all), len(multi_all)),
        }

    total_q = len(q_evals)
    succ_q = sum(1 for q in q_evals if q["status"] == "SUCCESS")
    unans_scorable = [q for q in unans_all if q["retrieval_scorable"]]

    metrics = {
        "run_id": config.get("run_id") or run_dir.name,
        "target_system": "WeKnora",
        "mode": mode,
        "evidence_source": evidence_source,
        "avg_context_chunks": avg_context_chunks,
        "total_questions_evaluated": total_q,
        "chunk_mapping": {
            "total_wk_chunks": len(wk_index.chunks),
            "mapped_refs": mapped_refs,
            "header_only_refs": header_only_refs,
            "unmapped_refs": unmapped_refs,
            "method_counts": dict(method_counts),
        },
        "retrieval": {
            "all_answerable": compute_retrieval_group(answerable_all, len(answerable_all)),
            "single_evidence": compute_retrieval_group(single_all, len(single_all)),
            "multi_evidence": compute_retrieval_group(multi_all, len(multi_all)),
            "by_source": by_source,
            "by_source_and_type": by_source_and_type,
        },
        "tool_retrieval": tool_retrieval_summary,
        "performance": {
            "total_questions": total_q,
            "request_success_count": succ_q,
            "request_success_rate": round(succ_q / total_q, 4) if total_q else None,
            "client_ttft_ms": summarize_numbers(client_ttfts),
            "client_latency_ms": summarize_numbers(client_lats),
            "error_counts": dict(error_counts),
        },
        "unanswerable": {
            "count": len(unans_all),
            "succeeded": sum(1 for q in unans_all if q["status"] == "SUCCESS"),
            "scorable": len(unans_scorable),
            "avg_citation_count": round(sum(q["citation_count"] for q in unans_scorable) / len(unans_scorable), 2)
            if unans_scorable
            else None,
            "avg_context_chunks": round(sum(q["context_chunk_count"] for q in unans_scorable) / len(unans_scorable), 2)
            if unans_scorable
            else None,
            "judge_status": "pending_offline_judge",
        },
    }

    # Reconcile failures.jsonl
    all_failures = existing_failures + scoring_anomalies
    tmp_fail = fail_path.with_suffix(".tmp")
    with tmp_fail.open("w", encoding="utf-8") as f:
        for rec in all_failures:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    os.replace(tmp_fail, fail_path)

    # Save per_question.jsonl for accurate paired comparison
    tmp_pq = (run_dir / "per_question.jsonl").with_suffix(".tmp")
    with tmp_pq.open("w", encoding="utf-8") as f:
        for rec in q_evals:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    os.replace(tmp_pq, run_dir / "per_question.jsonl")

    tmp_metrics = (run_dir / "metrics.json").with_suffix(".tmp")
    tmp_metrics.write_text(json.dumps(metrics, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_metrics, run_dir / "metrics.json")

    report_md = build_report(run_dir, config, metrics, q_evals)
    tmp_rep = (run_dir / "report.md").with_suffix(".tmp")
    tmp_rep.write_text(report_md, encoding="utf-8")
    os.replace(tmp_rep, run_dir / "report.md")

    ov = metrics["retrieval"]["all_answerable"]
    print(
        f"Scored WeKnora ({mode}) {total_q}q (scorable={ov['scored_questions']}/{len(answerable_all)}): "
        f"Recall@5={ov['recall_at_5']}, MRR@5={ov['mrr_at_5']}, Complete@5={ov['complete_hit_at_5']}, "
        f"ContextRecall={ov['context_recall']}, unmapped_refs={unmapped_refs}",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        raise SystemExit(str(err)) from None
