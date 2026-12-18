import { useState, useEffect } from 'react'
import { Link, useLocation, useParams } from 'react-router-dom'
import { ArrowLeft, ArrowUpRight, Search } from 'lucide-react'
import { date, enc, useData } from '../../api/http'
import { Pager, State, ErrorText } from '../../ui/Common'
import { RecordedRounds } from './RetrievalRounds'
import type { Page } from '../../api/types'
import { Badge, Details, Identifier, ms, PageTitle, useListParams } from './Common'

export interface Run {
  traceId: string
  traceName: string
  entryMethod: string
  conversationId: string
  taskId: string
  username: string
  userId: string
  status: string
  errorMessage: string
  durationMs: number | null
  ttftMs: number | null
  question: string
  startTime: string
  endTime: string
}
interface Node {
  nodeId: string
  parentNodeId: string
  nodeType: string
  nodeName: string
  depth: number
  className: string
  methodName: string
  status: string
  errorMessage: string
  durationMs: number | null
  startTime: string
  endTime: string
  extraData: string
}
const path = '/rag/traces/runs'
const fields = ['traceId', 'conversationId', 'taskId']
export function RunTable({ runs }: { runs: Run[] }) {
  const loc = useLocation()
  return (
    <div className="gridtable traces">
      <div className="tablehead">
        <span>链路 / 开始时间</span>
        <span>发起人</span>
        <span>状态</span>
        <span>首字耗时</span>
        <span>总耗时</span>
        <span>详情</span>
      </div>
      {runs.map((r) => (
        <div key={r.traceId} className="record">
          <div>
            <Link to={'/admin/traces/' + enc(r.traceId)} state={{ from: loc.pathname + loc.search }}>
              {r.traceName || '问答链路'} <small>· {date(r.startTime)}</small>
            </Link>
            <Identifier value={r.traceId} />
          </div>
          <span>{r.username || r.userId || '—'}</span>
          <Badge value={r.status} />
          <span>
            <small className="mobile-label">首字 </small>
            {ms(r.ttftMs)}
          </span>
          <span>
            <small className="mobile-label">总计 </small>
            {ms(r.durationMs)}
          </span>
          <Link
            className="inspect"
            to={'/admin/traces/' + enc(r.traceId)}
            state={{ from: loc.pathname + loc.search }}
          >
            查看
            <ArrowUpRight />
          </Link>
        </div>
      ))}
      {!runs.length && <div className="empty">暂无匹配的链路。可调整筛选条件或稍后刷新。</div>}
    </div>
  )
}
export function Traces({ size }: { size: number }) {
  const { page, change, p, query, reset, update } = useListParams(size)
  const url = path + '?' + query([...fields, 'status'])
  const q = useData<Page<Run>>(url)
  const selected = fields.find((f) => p.has(f)) || 'traceId'
  return (
    <main className="page admin">
      <PageTitle title="链路管理" note="按请求追踪问答过程，定位耗时与异常节点。" refresh={q.refetch} />
      <form
        className="row toolbar filters"
        key={p.toString()}
        onSubmit={(e) => {
          e.preventDefault()
          const form = new FormData(e.currentTarget)
          update({
            traceId: '',
            taskId: '',
            conversationId: '',
            [String(form.get('field'))]: String(form.get('value')).trim(),
            status: String(form.get('status')),
          })
        }}
      >
        <select name="field" aria-label="查询字段" defaultValue={selected}>
          <option value="traceId">链路 ID</option>
          <option value="taskId">任务 ID</option>
          <option value="conversationId">会话 ID</option>
        </select>
        <input
          name="value"
          aria-label="完整标识"
          placeholder="输入完整 ID"
          defaultValue={p.get(selected) || ''}
        />
        <select name="status" aria-label="执行状态" defaultValue={p.get('status') || ''}>
          <option value="">全部状态</option>
          <option value="RUNNING">运行中</option>
          <option value="SUCCESS">成功</option>
          <option value="FAILED">失败</option>
        </select>
        <button className="primary">
          <Search />
          查询
        </button>
        <button
          type="button"
          onClick={(e) => {
            e.currentTarget.form?.reset()
            reset()
          }}
        >
          重置
        </button>
      </form>
      <State q={q} />
      {q.data && !q.error && (
        <>
          <RunTable runs={q.data.records} />
          <Pager total={q.data.total} page={page} set={change} size={size} />
        </>
      )}
    </main>
  )
}
export function TraceDetail() {
  const { traceId = '' } = useParams(),
    loc = useLocation()
  const q = useData<{ run: Run; nodes: Node[] }>(path + '/' + enc(traceId)),
    r = q.data?.run
  const [failed, filter] = useState(false),
    refetch = q.refetch
  useEffect(() => {
    if (r?.status !== 'RUNNING' || q.error) return
    let tick = 0
    const timer = setInterval(() => {
      refetch()
      if (++tick === 30) clearInterval(timer)
    }, 3000)
    return () => clearInterval(timer)
  }, [traceId, r?.status, q.error, refetch])
  const nodes = (q.data?.nodes || []).filter((n) => !failed || n.status === 'FAILED')
  const offsetOf = (n: Node) =>
    Math.max(0, Date.parse(n.startTime) - Date.parse(r?.startTime || '')) || 0
  const elapsed = (q.data?.nodes || []).reduce(
    (total, n) => Math.max(total, offsetOf(n) + (n.durationMs || 0)),
    Math.max(1, r?.durationMs || 0),
  )
  return (
    <main className="page admin">
      <Link to={loc.state?.from || '/admin/traces'} className="back">
        <ArrowLeft />
        返回列表
      </Link>
      <PageTitle title="链路详情" refresh={refetch}>
        {r && <Badge value={r.status} />}
      </PageTitle>
      <State q={q} />
      {r && !q.error && (
        <>
          <section className="run-info">
            <h2>{r.traceName || '问答请求'}</h2>
            <div className="row split">
              <span>
                {r.username || r.userId} · {date(r.startTime)}
              </span>
              <span>
                首字 {ms(r.ttftMs)} · 总计 {ms(r.durationMs)}
              </span>
            </div>
            <dl>
              <dt>链路 ID</dt>
              <dd>
                <Identifier value={r.traceId} />
              </dd>
              <dt>任务 ID</dt>
              <dd>
                <Identifier value={r.taskId} />
              </dd>
              <dt>会话 ID</dt>
              <dd>
                <Identifier value={r.conversationId} />
              </dd>
            </dl>
            <ErrorText value={r.errorMessage} />
            {r.question && (
              <details>
                <summary>查看原问题</summary>
                <pre>{r.question}</pre>
              </details>
            )}
          </section>
          <div className="row split">
            <h2>执行节点 · {nodes.length}</h2>
            <label className="check">
              <input type="checkbox" checked={failed} onChange={(e) => filter(e.target.checked)} />
              仅看失败
            </label>
          </div>
          <div className="steps">
            {nodes.map((n) => {
              const offset = offsetOf(n)
              const start = Math.min(100, (offset / elapsed) * 100),
                width = Math.min(100 - start, ((n.durationMs || 0) / elapsed) * 100)
              return (
                <details key={n.nodeId}>
                  <summary>
                    <span style={{ paddingLeft: Math.min(n.depth || 0, 4) * 12 }}>
                      {n.nodeName || n.nodeType}
                    </span>
                    <span className="duration" title={'开始于 +' + ms(offset)}>
                      {n.durationMs != null && <i style={{ left: start + '%', width: width + '%' }} />}
                    </span>
                    <span>{ms(n.durationMs)}</span>
                    <Badge value={n.status} />
                  </summary>
                  <div>
                    <ErrorText value={n.errorMessage} />
                    <p>
                      {n.nodeType} · +{ms(offset)} · {n.className} {n.methodName}
                    </p>
                    <Identifier value={n.nodeId} />
                    {n.nodeType === 'RETRIEVAL' && <RecordedRounds data={n.extraData} />}
                    <Details value={n.extraData} />
                  </div>
                </details>
              )
            })}
            {!nodes.length && <p className="empty">暂无符合条件的节点。</p>}
          </div>
        </>
      )}
    </main>
  )
}
