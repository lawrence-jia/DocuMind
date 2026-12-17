import { useState } from 'react'
import { Link } from 'react-router-dom'
import { ArrowRight, ArrowUpRight } from 'lucide-react'
import { date, useData } from '../../api/http'
import type { Page } from '../../api/types'
import { State } from '../../ui/Common'
import { PageTitle, ms } from './Common'
import { RunTable, type Run } from './Traces'

type Overview = { updatedAt: number; kpis: Record<string, { value: number; delta: number }> }
type Performance = {
  successRate: number | null
  avgLatencyMs: number | null
  p95LatencyMs: number | null
  slowRate: number | null
  noDocRate: number | null
}
type Point = { ts: number; value: number | null }
const root = '/admin/dashboard/'
const metrics = {
  messages: '消息量',
  sessions: '新会话',
  activeUsers: '活跃用户',
  avgLatency: '平均耗时',
}
const cards = [
  ['活跃用户', 'activeUsers', '/admin/users'],
  ['新会话', 'sessions24h', '/admin/traces'],
  ['消息量', 'messages24h', '/admin/traces'],
  ['知识库', 'totalKnowledgeBases', '/knowledge'],
]
export function pct(n: number | null) {
  return n == null ? '—' : n.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + '%'
}
function Chart({ points, hourly, latency }: { points: Point[]; hourly: boolean; latency: boolean }) {
  const [selected, select] = useState<number>()
  const peak = Math.max(...points.map((p) => p.value ?? 0))
  const i = selected ?? points.findLastIndex((p) => p.value != null && p.value === peak)
  const p = points[i]
  function describe({ ts, value }: Point) {
    return date(ts) + ' 起 · ' + (latency ? ms(value) : (value ?? '无数据'))
  }
  if (points.every((p) => p.value == null)) return <p className="empty">本时段暂无采样。</p>
  return (
    <>
      <small>{p && describe(p)}</small>
      <div className="bars" onMouseLeave={() => select(undefined)}>
        {points.map((point, j) => (
          <button
            key={point.ts}
            className={i === j ? 'selected' : ''}
            aria-label={describe(point)}
            title={describe(point)}
            onMouseEnter={() => select(j)}
            onFocus={() => select(j)}
            onClick={() => select(j)}
          >
            <i style={{ height: (peak && point.value ? (point.value / peak) * 100 : 0) + '%' }} />
            {j % Math.ceil(points.length / 7) === 0 && (
              <span>{hourly ? date(point.ts).slice(-5) : date(point.ts).slice(0, 5)}</span>
            )}
          </button>
        ))}
      </div>
    </>
  )
}
export default function Dashboard() {
  const [period, set] = useState('24h'),
    [metric, pick] = useState('messages')
  const filter = '?window=' + period,
    hourly = period === '24h'
  const overview = useData<Overview>(root + 'overview' + filter)
  const perf = useData<Performance>(root + 'performance' + filter)
  const trends = useData<{ series: { data: Point[] }[] }>(
    root + 'trends' + filter + '&metric=' + metric + '&granularity=' + (hourly ? 'hour' : 'day'),
  )
  const runs = useData<Page<Run>>('/rag/traces/runs?current=1&size=5')
  const p = perf.data,
    info = overview.data
  return (
    <main className="page admin">
      <PageTitle
        title="运行概览"
        note={info ? '统计更新于 ' + date(info.updatedAt) : undefined}
        refresh={() => [overview, perf, trends, runs].forEach((q) => q.refetch())}
      >
        <select aria-label="统计周期" value={period} onChange={(e) => set(e.target.value)}>
          <option value="24h">近 24 小时</option>
          <option value="7d">近 7 天</option>
          <option value="30d">近 30 天</option>
        </select>
      </PageTitle>
      <State q={overview} />
      {info && !overview.error && (
        <div className="metrics">
          {cards.map(([name, key, url]) => {
            const k = info.kpis[key]
            return (
              <Link to={url} key={key}>
                <span>
                  {name}
                  <ArrowUpRight />
                </span>
                <strong>{k.value.toLocaleString()}</strong>
                <small>
                  {key === 'totalKnowledgeBases'
                    ? '共 ' + info.kpis.totalDocuments.value + ' 份文档'
                    : key === 'activeUsers'
                      ? '共 ' + info.kpis.totalUsers.value + ' 个账号'
                      : '较上期 ' + (k.delta > 0 ? '+' : '') + k.delta}
                </small>
              </Link>
            )
          })}
        </div>
      )}
      <div className="summary-grid">
        <section>
          <div className="row split">
            <h2>问答趋势</h2>
            <select aria-label="趋势指标" value={metric} onChange={(e) => pick(e.target.value)}>
              {Object.entries(metrics).map(([id, name]) => (
                <option key={id} value={id}>
                  {name}
                </option>
              ))}
            </select>
          </div>
          <State q={trends} />
          {trends.data && !trends.error && (
            <Chart
              key={metric + period}
              points={trends.data.series[0]?.data || []}
              hourly={hourly}
              latency={metric === 'avgLatency'}
            />
          )}
        </section>
        <section className="performance">
          <h2>响应质量</h2>
          <State q={perf} />
          {p && !perf.error && (
            <dl>
              <dt>成功率</dt>
              <dd>{pct(p.successRate)}</dd>
              <dt>平均耗时</dt>
              <dd>{ms(p.avgLatencyMs)}</dd>
              <dt>P95 耗时</dt>
              <dd>{ms(p.p95LatencyMs)}</dd>
              <dt>慢请求占比</dt>
              <dd>{pct(p.slowRate)}</dd>
              <dt>无文档占比</dt>
              <dd>{pct(p.noDocRate)}</dd>
            </dl>
          )}
        </section>
      </div>
      <div className="row split">
        <h2>最近链路</h2>
        <Link className="inspect" to="/admin/traces">
          全部链路
          <ArrowRight />
        </Link>
      </div>
      <State q={runs} />
      {runs.data && !runs.error && <RunTable runs={runs.data.records} />}
    </main>
  )
}
