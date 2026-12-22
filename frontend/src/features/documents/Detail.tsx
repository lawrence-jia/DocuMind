import { useState, useEffect } from 'react'
import { useParams, Link, useLocation } from 'react-router-dom'
import { ArrowLeft, RefreshCw } from 'lucide-react'
import { useData, api, date, enc, refresh } from '../../api/http'
import type { Page, Document } from '../../api/types'
import { Action, Pager, State, ErrorText } from '../../ui/Common'
import { reload } from '../knowledge/Knowledge'
import { docPath, Status, available, active } from './Documents'
interface Processing {
  version: number
  stage: string
  status: string
  errorMessage: string
  errors: string
  pending: number
  summary: string
}
interface Task {
  id: string
  kind: string
  attempts: number
  status: string
  errorMessage: string
}
interface Chunk {
  id: string
  content: string
  chunkIndex: number
  enabled: number
}
interface Log {
  id: string
  stage: string
  status: string
  startTime: string
  errorMessage: string
}
interface Preview {
  children: { content: string }[]
  childCount: number
  parentCount: number
}
export default function Detail() {
  const { doc = '', kb = '' } = useParams(),
    path = docPath(doc),
    back = useLocation().state?.back || '/knowledge/' + enc(kb)
  const q = useData<Document>(path),
    progress = useData<Processing>(path + '/processing'),
    p = progress.data,
    d = q.data
  const [tab, set] = useState('处理任务'),
    [page, change] = useState(1),
    [preview, show] = useState<Preview>()
  const pageQuery = 'current=' + page + '&size=10'
  const tasks = useData<Page<Task>>(
    path + '/processing/tasks?version=' + p?.version + '&' + pageQuery,
    p?.version != null && tab === '处理任务',
  )
  const text = useData<string>(path + '/preview', tab === '原文预览')
  const chunks = useData<Page<Chunk>>(path + '/chunks?' + pageQuery, tab === '文档分块')
  const logs = useData<Page<Log>>(path + '/chunk-logs?' + pageQuery, tab === '切分日志')
  const busy = active(p?.status || '') || active(d?.status || '')
  useEffect(() => {
    if (!busy) return
    let ticks = 0
    const timer = setInterval(() => {
      refresh(path)
      if (++ticks >= 40) clearInterval(timer)
    }, 3000)
    return () => clearInterval(timer)
  }, [busy, path, p?.version])
  async function command(suffix: string, method = 'POST') {
    await api(path + suffix, method)
    show(undefined)
    await reload()
  }
  const paged =
    tab === '处理任务'
      ? tasks.data
      : tab === '文档分块'
        ? chunks.data
        : tab === '切分日志'
          ? logs.data
          : null
  return (
    <main className="page">
      <Link className="back" to={back}>
        <ArrowLeft />
        返回文档
      </Link>
      <State q={q} />
      {d && (
        <>
          <div className="row split">
            <h1>{d.docName}</h1>
            <button className="icon" aria-label="刷新" onClick={reload}>
              <RefreshCw />
            </button>
          </div>
          <div className="row">
            <Status d={d} />
            <small>
              {d.parserEngine} · {d.chunkStrategy} · {d.chunkCount ?? 0} 个分块
            </small>
            {available(d) && (
              <Link className="primary" to={'/admin/feedback?kb=' + enc(d.kbId)}>
                检索回放
              </Link>
            )}
          </div>
          <p>文档 ID · {d.id}</p>
          <section>
            <h2>处理进度</h2>
            <State q={progress} />
            {p && (
              <p>
                版本 {p.version} · {p.stage || p.status}{' '}
                {p.pending ? ' · 待处理 ' + p.pending + ' 项' : ''}
              </p>
            )}
            <ErrorText value={p?.errorMessage} />
            {p?.errors && p.errors !== '{}' && p.errors !== '[]' && (
              <details>
                <summary>诊断详情</summary>
                <pre>{p.errors}</pre>
              </details>
            )}
            {p?.summary && <p>{p.summary}</p>}
            <div className="row">
              {busy ? (
                <Action
                  danger
                  title="取消处理"
                  confirm={'取消 ' + d.docName + ' 的第 ' + p?.version + ' 版处理？'}
                  disabled={!p || !active(p.status)}
                  run={() => command('/cancel-processing?version=' + p?.version)}
                />
              ) : (
                <>
                  <Action
                    title="切分预览"
                    run={async () => show(await api<Preview>(path + '/chunk-preview', 'POST', {}))}
                  />
                  <Action
                    title={d.chunkCount ? '重新分块' : '开始分块'}
                    disabled={!d.enabled}
                    confirm={
                      '使用 ' + d.chunkStrategy + ' 处理 ' + d.docName + '。发布后将更新检索内容。'
                    }
                    run={() => command('/chunk')}
                  />
                  <Action
                    title={d.enabled ? '停用文档' : '启用文档'}
                    confirm={'变更 ' + d.docName + ' 的检索开关？'}
                    run={() => command('/enable?value=' + !d.enabled, 'PATCH')}
                  />
                </>
              )}
            </div>
            {preview && (
              <>
                <p>
                  预览 · {preview.childCount} 个子块，{preview.parentCount} 个父块
                </p>
                {preview.children.map((c, i) => (
                  <pre key={i}>{c.content}</pre>
                ))}
                <button onClick={() => show(undefined)}>收起预览</button>
              </>
            )}
          </section>
          <div className="tabs row">
            {['处理任务', '原文预览', '文档分块', '切分日志'].map((t) => (
              <button
                aria-pressed={t === tab}
                key={t}
                onClick={() => {
                  set(t)
                  change(1)
                }}
              >
                {t}
              </button>
            ))}
          </div>
          {tab === '处理任务' && (
            <>
              <State q={tasks} />
              {tasks.data?.records.map((t) => (
                <div className="item" key={t.id}>
                  {t.kind} · {t.status} · 已尝试 {t.attempts} 次<ErrorText value={t.errorMessage} />
                </div>
              ))}
            </>
          )}
          {tab === '原文预览' && (
            <>
              <State q={text} />
              {text.data != null && <pre>{text.data || '未提取到正文'}</pre>}
            </>
          )}
          {tab === '文档分块' && (
            <>
              <State q={chunks} />
              {chunks.data?.records.map((c) => (
                <section key={c.id}>
                  <div className="row split">
                    <strong>分块 {c.chunkIndex}</strong>
                    <Action
                      title={c.enabled ? '停用分块' : '启用分块'}
                      disabled={busy || (!c.enabled && !d.enabled)}
                      confirm={'更改分块 ' + c.id + ' 的检索状态？'}
                      run={() =>
                        command('/chunks/' + enc(c.id) + '/enable?value=' + !c.enabled, 'PATCH')
                      }
                    />
                  </div>
                  <pre>{c.content}</pre>
                </section>
              ))}
            </>
          )}
          {tab === '切分日志' && (
            <>
              <State q={logs} />
              {logs.data?.records.map((l) => (
                <div className="item" key={l.id}>
                  {date(l.startTime)} · {l.stage} · {l.status}
                  <ErrorText value={l.errorMessage} />
                </div>
              ))}
            </>
          )}
          {paged &&
            (!paged.total ? (
              <p>暂无记录。</p>
            ) : (
              <Pager page={page} set={change} size={10} total={paged.total} />
            ))}
        </>
      )}
    </main>
  )
}
