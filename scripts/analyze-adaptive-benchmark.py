"""Read-only stage analysis for bench1000 DocuMind results and corresponding PostgreSQL traces.

Example: python3 scripts/analyze-adaptive-benchmark.py /path/to/run
Requires answers.jsonl or results.jsonl and started.txt (local DB timestamp).
Passage-ID coverage includes title-only chunks. Keep it separate from the evaluator's text Recall.
"""
import argparse
import collections
import datetime
import json
from pathlib import Path
import statistics
import subprocess


def query(container, sql):
    command = ['docker', 'exec', '-i', container, 'sh', '-c',
               'PGOPTIONS="-c default_transaction_read_only=on" psql -v ON_ERROR_STOP=1 -XAtq -U "$POSTGRES_USER" -d "$POSTGRES_DB"']
    return subprocess.check_output(command, input=sql, text=True).splitlines()


def analyze(folder, container):
    start = datetime.datetime.fromisoformat((folder / 'started.txt').read_text().strip()).isoformat()
    results = folder / 'results.jsonl'
    if not results.exists():
        results = folder / 'answers.jsonl'
    samples = {x['question']: x for x in map(json.loads, results.open()) if not x.get('error')}
    rows = query(container, f"""
        select json_build_object('question',r.extra_data::jsonb->>'question',
                   'trace',n.trace_id,'retrievalMs',n.duration_ms,'data',n.extra_data::jsonb)
          from t_rag_trace_node n join t_rag_trace_run r using(trace_id)
         where n.class_name='AdaptiveRag' and n.method_name='run' and n.status='SUCCESS'
           and n.start_time >= timestamp '{start}' and n.extra_data::jsonb ? 'evidenceStatus'
         order by n.start_time;
    """)
    traces = {t['question']:t for t in map(json.loads, rows) if t['question'] in samples}
    if len(traces) != len(samples):
        raise ValueError('Missing completed traces. Check run timestamps and database.')
    kb_ids = {int(k) for t in traces.values() for k in t['data']['kbIds']}
    # A long passage can span several chunks. Map them to their preceding heading within the same publication.
    rows = query(container, f"""
        with chunks as (
          select kb_id,doc_id,parse_version,id,chunk_index,
                 substring(content from '^## Passage ([0-9]+)')::int pid
            from t_knowledge_chunk where kb_id in ({','.join(repr(str(i)) for i in kb_ids)})
        ), numbered as (
          select *,count(pid) over (partition by kb_id,doc_id,parse_version order by chunk_index,id) as grp
          from chunks
        )
        select kb_id || ':' || id, max(pid) over (partition by kb_id,doc_id,parse_version,grp) from numbered;
    """)
    pids = {key:int(pid) for key,pid in (line.split('|') for line in rows) if pid}
    report = []
    for question, sample in samples.items():
        t = traces[question]
        d = t['data']
        gt = set(sample['ground_truth_pids'])

        def covered(ids):
            return gt.intersection(pids.get(key) for key in ids)

        def recall(ids):
            return len(covered(ids)) / len(gt)

        raw, comparisons, levels = set(), [], []
        for r in d['rounds']:
            for search in r['searches']:
                for channel in search['channels']:
                    raw.update(channel['ids'])
                if search.get('ranking') == 'JEV':
                    comparisons.append(dict(level=r['level'], before=recall(search['pool'][:10]),
                                            after=recall(search['ranked'][:10])))
            if 'selected' in r:
                levels.append(dict(level=r['level'], selected=recall(r['selected']), quality=r['quality'],
                                   raw=recall(raw), added=len(r['added']), dropped=len(r['dropped'])))
        selected=d['rounds'][-1].get('finalIds',[])
        report.append(dict(key=sample['key'], trace=t['trace'], status=d['evidenceStatus'],
                           retrievalMs=t['retrievalMs'], levels=levels, pairedRanks=comparisons,
                           rawPassageCoverage=recall(raw), finalPassageCoverage=recall(selected),
                           agentStop=d['rounds'][-1].get('agentStop'), skipL1=bool(d['rounds'][0].get('skipL1')),
                           missingRaw=sorted(gt-covered(raw)), lost=sorted(covered(raw)-covered(selected))))
    (folder/'stages.jsonl').write_text(''.join(json.dumps(r)+'\n' for r in report))
    print('Questions', len(report), collections.Counter(r['status'] for r in report))
    for key in ('rawPassageCoverage','finalPassageCoverage'):
        print(key, round(statistics.mean(r[key] for r in report),4), 'all',sum(r[key]==1 for r in report))
    for level in (1,2,3):
        pairs = [p for r in report for p in r['pairedRanks'] if p['level']==level]
        if pairs:
            print('Level',level,'paired searches',len(pairs),
                  {k:round(statistics.mean(p[k] for p in pairs),4) for k in ('before','after')})


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder',type=Path)
    parser.add_argument('--container',default='documind-bench-postgres')
    args = parser.parse_args()
    analyze(args.folder,args.container)
