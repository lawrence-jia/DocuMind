#!/usr/bin/env python3
"""Build one local DocuMind benchmark from the existing evaluation archive."""
import argparse
import csv
import hashlib
import json
import re
import sqlite3
import tempfile
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
ARCHIVE = HERE.parents[1] / "方案评估/检索评估/datasets"
SOURCES = {
    "enterprise": ("06_enterprise_rag_100", 10000),
    "crud": ("04_crud_rag_zh_200", 2000),
    "musique": ("03_musique_150", 11656),
    "multihop": ("05_multihop_rag_200", 609),
}
# One-based rows in the original MultiHop-RAG file, with a required subject.
NEGATIVES = {
    50: "Suhana Khan", 126: "Shubha Satheesh", 144: "Oleg Fomenko", 160: "Heather Knight",
    209: "Rajat Taneja", 487: "Synchrony Financial", 537: "Eny Lee Parker",
    632: "TomTom Junction Analytics", 735: "Surin Kim", 924: "Malini Goyal",
    1068: "Scott McCartney", 1095: "Overture Foundation", 1174: "Crown Castle",
    1313: "Shreyanka Patil", 1769: "Michelle Gass", 1879: "Andrew Beaton",
    1915: "Prashanth Prakash", 1972: "Anthony Melone", 2324: "Gauri Khan", 2524: "Bogdan Popa",
}


def check(ok, message):
    if not ok:
        raise ValueError(message)


def rows(path):
    with path.open(encoding="utf-8") as f:
        return [json.loads(line) for line in f]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_corpus(files, count):
    corpus = {}
    for path in files:
        fields = re.split(r"^## Passage (\d+)\n", path.read_text(encoding="utf-8"), flags=re.M)
        check(not fields[0].strip(), f"Unexpected preamble in {path}")
        for pid, text in zip(fields[1::2], fields[2::2]):
            pid = int(pid)
            check(pid not in corpus and text.strip(), f"Invalid passage {pid} in {path}")
            corpus[pid] = text.strip()
    check(set(corpus) == set(range(1, count + 1)), f"Expected consecutive ids 1..{count}")
    return corpus


def select(source, pool, enterprise, raw):
    def take(n, candidates):
        ordered = sorted(candidates, key=lambda r: digest(f"42|{source}|{r['qid']}".encode()))
        check(len(ordered) >= n, f"Insufficient samples for {source}")
        return ordered[:n]

    if source == "enterprise":
        meta = {r["qid"]: r for r in rows(enterprise / "question_meta.jsonl")}
        for r in pool:
            m = meta[r["qid"]]
            check(r["pids"] == m["expected_pids"], f"Enterprise qrels changed: {r['qid']}")
            r["question_type"] = m["question_type"]
        return (take(60, (r for r in pool if len(r["pids"]) == 1)) +
                take(20, (r for r in pool if 2 <= len(set(r["pids"])) <= 6)))
    if source == "crud":
        return [r for n in (1, 2, 3) for r in take(20, (
            q for q in pool if q["question_type"].startswith(f"questanswer_{n}doc") and len(q["pids"]) == n))]
    if source == "musique":
        for r in pool:
            r["question_type"] = f"{r['hops']}hop"
        return [r for n in (2, 3, 4) for r in take(10, (q for q in pool if q["hops"] == n))]

    original = json.loads(raw.read_text(encoding="utf-8"))
    index = {r["query"]: i for i, r in enumerate(original, 1)}
    picked = take(2, (r for r in pool if r["question_type"] == "inference_query"))
    for kind in ("comparison_query", "temporal_query"):
        for answer in ("yes", "no"):
            picked += take(2, (r for r in pool if r["question_type"] == kind and r["answer"].lower() == answer))
    for r in picked:
        r["qid"] = index[r["question"]]
        check(original[r["qid"] - 1]["answer"] == r["answer"], "MultiHop answer mismatch")
    for i, subject in NEGATIVES.items():
        r = original[i - 1]
        check(r["question_type"] == "null_query" and not r["evidence_list"]
              and r["answer"] == "Insufficient information." and subject in r["query"], f"Invalid null query {i}")
        picked.append(dict(qid=i, question=r["query"], answer=r["answer"], question_type="null_query",
                           pids=[], passages=[], missing_subject=subject))
    return picked


def build(root, out, db):
    bench = root / "benchmark_1000"
    enterprise = root / "EnterpriseRAG-Bench/dataset_470_10k"
    upload = out / "upload"
    upload.mkdir()
    db.executescript("""
        PRAGMA foreign_keys = ON;
        CREATE TABLE passages(pid INTEGER PRIMARY KEY, source TEXT, source_pid INTEGER,
            part TEXT, body TEXT NOT NULL, UNIQUE(source, source_pid));
        CREATE TABLE questions(qid INTEGER PRIMARY KEY, source TEXT, source_qid INTEGER,
            question_type TEXT, question TEXT UNIQUE, answer TEXT, answerable INTEGER, missing_subject TEXT,
            UNIQUE(source, source_qid));
        CREATE TABLE qrels(qid INTEGER REFERENCES questions, pid INTEGER REFERENCES passages,
            PRIMARY KEY(qid,pid));
    """)
    cases, offset, part = [], 0, 0
    for source, (folder, count) in SOURCES.items():
        base = bench / folder
        files = (sorted((enterprise / "upload_parts").glob("*.md")) if source == "enterprise"
                 else [base / "corpus_by_heading.md"])
        corpus = read_corpus(files, count)
        text = " ".join(" ".join(corpus.values()).casefold().split())
        for subject in NEGATIVES.values():
            check(subject.casefold() not in text, f"Recheck negative: {subject} in {source}")

        # Only corpus content can reach the import directory. Never split a passage across files.
        buf = bytearray()
        for pid, body in sorted(corpus.items()):
            block = f"## Passage {offset + pid}\n\n{body}\n\n".encode()
            if buf and len(buf) + len(block) > 1_500_000:
                (upload / name).write_bytes(buf)
                buf.clear()
            if not buf:
                part += 1
                name = f"dm200_{part:03}.md"
            buf.extend(block)
            db.execute("INSERT INTO passages VALUES(?,?,?,?,?)", (offset + pid, source, pid, name, body))
        (upload / name).write_bytes(buf)

        selected = select(source, rows(base / "dataset.jsonl"), enterprise, bench / "raw/multihop_rag/MultiHopRAG.json")
        for r in selected:
            ids = r["pids"]
            check(len(ids) == len(set(ids)) and bool(ids) == (r["question_type"] != "null_query")
                  and [corpus[i] for i in ids] == [s.strip() for s in r["passages"]],
                  f"Evidence mismatch for {source}/{r['qid']}")
            check(r["question"].strip() and r["answer"].strip(), "Empty question or reference")
            cases.append(dict(source=source, source_qid=r["qid"], question_type=r["question_type"],
                              question=r["question"], answer=r["answer"], answerable=bool(ids),
                              missing_subject=r.get("missing_subject"), pids=[i + offset for i in ids],
                              passages=[corpus[i] for i in ids]))
        offset += count

    check(Counter(min(len(q["pids"]), 2) for q in cases) == {0: 20, 1: 80, 2: 100}, "Wrong mix")
    cases.sort(key=lambda q: digest(q["question"].encode()))
    questions = out / "dataset.jsonl"
    with questions.open("w", encoding="utf-8") as f, (out / "questions.csv").open(
        "w", encoding="utf-8-sig", newline=""
    ) as sheet:
        writer = csv.writer(sheet)
        writer.writerow(["题号", "来源", "原题号", "题型", "问题", "可回答", "参考答案", "证据编号"])
        for i, q in enumerate(cases, 1):
            db.execute("INSERT INTO questions VALUES(?,?,?,?,?,?,?,?)",
                       (i, q["source"], q["source_qid"], q["question_type"], q["question"],
                        q["answer"], q["answerable"], q["missing_subject"]))
            db.executemany("INSERT INTO qrels VALUES(?,?)", [(i, pid) for pid in q["pids"]])
            f.write(json.dumps(dict(qid=i, **q), ensure_ascii=False) + "\n")
            writer.writerow([i, q["source"], q["source_qid"], q["question_type"], q["question"],
                             "是" if q["answerable"] else "否", q["answer"], " ".join(map(str, q["pids"]))])
    check(db.execute("PRAGMA integrity_check").fetchone() == ("ok",), "SQLite integrity failure")
    check(not db.execute("PRAGMA foreign_key_check").fetchall(), "Dangling qrels")
    corpus_hash = hashlib.sha256()
    for path in sorted(upload.glob("*.md")):
        corpus_hash.update(path.read_bytes())
    return dict(questions=len(cases), passages=offset, parts=part, qrels=sum(len(q["pids"]) for q in cases),
                dataset_sha256=digest(questions.read_bytes()), corpus_sha256=corpus_hash.hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=ARCHIVE)
    parser.add_argument("--out", type=Path, default=HERE / "data/dm200")
    args = parser.parse_args()
    if args.out.exists():
        parser.error("Output exists. Choose a new --out directory.")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.out.parent) as tmp:
        out = Path(tmp) / "dm200"
        out.mkdir()
        db = sqlite3.connect(out / "dm200.sqlite")
        try:
            with db:
                summary = build(args.source, out, db)
        finally:
            db.close()
        expected = json.loads((HERE / "dm200.lock.json").read_text(encoding="utf-8"))
        check(summary == expected, "DM200 contents changed. Check the input archive against dm200.lock.json.")
        manifest = json.dumps(summary, indent=2) + "\n"
        (out / "manifest.json").write_text(manifest, encoding="utf-8")
        out.rename(args.out)
        print(manifest)


if __name__ == "__main__":
    main()
