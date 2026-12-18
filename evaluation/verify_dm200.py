#!/usr/bin/env python3
"""Read-only checks for the published DM200 corpus. No inference calls."""
import hashlib
import json
import sqlite3
from collections import Counter
from datetime import datetime

from prepare_dm200 import (ALIAS, BASE, COLLECTION, DATA, DIM, HERE, LOCK, MODEL, corpus,
                           documents, knowledge_base, require, sql)


def passage_hashes(db, expected):
    # Rebuild each upload from its passage IDs, including the original section boundaries.
    hashes = {}
    for name, digest in expected.items():
        rows = db.execute("SELECT pid,body FROM passages WHERE part=? ORDER BY pid", (name,))
        text = "".join(f"## Passage {pid}\n\n{body}\n\n" for pid, body in rows)
        require(hashlib.sha256(text.encode()).hexdigest() == digest, f"Passage mismatch: {name}")
        # The parser drops NUL/BOM and the splitter trims whitespace at chunk boundaries.
        normalized = text.translate(str.maketrans("", "", " \t\n\r\f\0\ufeff"))
        hashes[name] = hashlib.sha256(normalized.encode()).hexdigest()
    return hashes


def main():
    expected = corpus()
    kb = knowledge_base()
    require(kb, "DM200 is not initialized")
    states = documents(kb, expected)
    signature = hashlib.sha256(json.dumps(
        ["openai", MODEL, BASE], separators=(",", ":")).encode()).hexdigest()
    # Match the service's model signature and hash of the actual embedding input.
    rows = sql(f"""
        SET paradedb.planner_warnings=off;
        SELECT json_build_array(d.doc_name, d.chunk_count, count(c.id),
            count(*) FILTER (WHERE c.id IS NOT NULL AND c.content ~ '^[[:space:]]*$'),
            count(*) FILTER (WHERE c.serving_eligible AND v.serving_eligible
                AND v.collection_name='{COLLECTION}' AND v.content=c.content
                AND vector_dims(v.embedding)={DIM} AND vector_norm(v.embedding)>0
                AND v.metadata->>'embedding_dimension'='{DIM}'
                AND v.metadata->>'embedding_model'='{ALIAS}'
                AND v.metadata->>'embedding_model_signature'='{signature}'
                AND v.metadata->>'kb_id'=c.kb_id AND v.metadata->>'doc_id'=c.doc_id
                AND v.metadata->>'parse_version'=c.parse_version::text
                AND v.metadata->>'embedding_input_sha256'=
                    encode(sha256(convert_to(c.index_content,'UTF8')),'hex')),
            encode(sha256(convert_to(translate(string_agg(c.content,'' ORDER BY c.chunk_index),
                E' \\t\\n\\r\\f', ''), 'UTF8')), 'hex'))
        FROM t_knowledge_document d
        LEFT JOIN t_knowledge_chunk c ON c.doc_id=d.id AND c.kb_id=d.kb_id
            AND c.parse_version=d.published_parse_version AND c.deleted=0
            AND c.published AND c.enabled=1 AND c.chunk_type='text'
        LEFT JOIN t_knowledge_vector v ON v.id=c.id
        WHERE d.kb_id='{kb}' AND d.enabled=1 AND d.deleted=0 AND d.status='completed'
        GROUP BY d.doc_name,d.chunk_count ORDER BY d.doc_name
    """)
    with sqlite3.connect((DATA / "dm200.sqlite").as_uri() + "?mode=ro", uri=True) as db:
        sources = dict(db.execute("SELECT DISTINCT part,source FROM passages"))
        for table in ("passages", "questions", "qrels"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == LOCK[table],
                    f"Unexpected row count in {table}")
        require(not db.execute("PRAGMA foreign_key_check").fetchone(), "Dangling evidence reference")
        hashes = passage_hashes(db, expected)
    require(sources.keys() == expected.keys(), "Passage manifest mismatch")
    counts, files = Counter(), Counter()
    for line in rows.splitlines():
        name, declared, chunks, blank, valid, text_hash = json.loads(line)
        require(declared == chunks == valid and chunks > 0 and blank == 0,
                f"{name}: declared={declared} chunks={chunks} blank={blank} valid={valid}")
        require(text_hash == hashes[name], f"Published text mismatch: {name}")
        counts[sources[name]] += chunks
        files[sources[name]] += 1
    total, published = sum(counts.values()), sum(files.values())
    print(f"Validated {published}/{len(expected)} files and {total} published vectors")
    require(published == len(expected) and set(states.values()) == {"completed"}, "Import incomplete")
    stored = int(sql(f"SELECT count(*) FROM t_knowledge_vector WHERE collection_name='{COLLECTION}'"))
    require(stored == total, f"Unexpected vectors: {stored - total}")
    report = [
        "# DM200 入库验收", "",
        f"本机核对时间为 {datetime.now():%Y-%m-%d %H:%M:%S}。知识库 ID 为 `{kb}`，集合为 `{COLLECTION}`。",
        f"向量模型为 `{MODEL}`，维度为 {DIM}。已启用向量检索和关键词检索。", "",
        "| 题源 | 文档数 | 已发布分块 | 验证通过的向量 |", "| --- | ---: | ---: | ---: |",
        *(f"| {s} | {files[s]} | {counts[s]:,} | {counts[s]:,} |" for s in sorted(files)),
        f"| 合计 | {published} | {total:,} | {stored:,} |", "",
        f"已按编号重建 {LOCK['passages']:,} 条原始段落，逐文件比对源文件哈希和按序拼接的已发布正文。"
        "正文比对忽略空白及解析时清理的 NUL、BOM。", "",
        f"已检查 {LOCK['questions']} 道题和 {LOCK['qrels']} 条证据关联的数量与外键，"
        "并核对分块非空、发布版本、向量维度、模型签名与输入哈希。检索质量需另行测评。",
    ]
    target = HERE / "results/dm200/report.md"
    target.parent.mkdir(exist_ok=True, parents=True)
    target.write_text("\n".join(report) + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as error:
        raise SystemExit(str(error)) from None
