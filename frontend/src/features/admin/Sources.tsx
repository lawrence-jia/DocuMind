import { useState, useEffect, type FormEvent } from 'react'
import { Link, useParams } from 'react-router-dom'
import { ArrowLeft, Plus } from 'lucide-react'
import { api, date, enc, message, refresh, useData } from '../../api/http'
import { Action, Dialog, ErrorText, State } from '../../ui/Common'
import { base, reload } from '../knowledge/Knowledge'
import { Badge, PageTitle } from './Common'
type Run = {
  id: string
  trigger: string
  status: string
  createTime: string
  startedAt: string
  finishedAt: string
  imported: number
  updated: number
  skipped: number
  failed: number
  message: string
}
type Source = {
  id: string
  kind: 'urls' | 'feed'
  name: string
  addresses: string
  intervalMinutes: number
  paused: boolean
  nextSyncAt: string
  latestRun?: Run
}
const frequencies: Record<number, string> = {
  0: '手动同步',
  15: '每 15 分钟',
  60: '每小时',
  360: '每 6 小时',
  1440: '每天',
}
function active(run?: Run) {
  return run?.status === 'queued' || run?.status === 'running'
}
function useSyncRefresh(pending: boolean, refetch: () => unknown) {
  useEffect(() => {
    if (!pending) return
    let ticks = 0
    const timer = setInterval(() => {
      refetch()
      if (++ticks === 40) clearInterval(timer)
    }, 3000)
    return () => clearInterval(timer)
  }, [pending, refetch])
}
function Result({ run }: { run: Run }) {
  return (
    <div className="item">
      <div className="row split">
        <Badge value={run.status} />
        <small>
          {date(run.startedAt || run.createTime)}
          {run.finishedAt && ' 至 ' + date(run.finishedAt)}
        </small>
      </div>
      {run.finishedAt && (
        <p>
          导入 {run.imported} · 更新 {run.updated} · 跳过 {run.skipped} · 失败 {run.failed}
        </p>
      )}
      {run.message && <p>{run.message}</p>}
    </div>
  )
}
function History({ path, close }: { path: string; close: () => void }) {
  const q = useData<Run[]>(path + '/runs')
  useSyncRefresh(!q.error && active(q.data?.[0]), q.refetch)
  return (
    <Dialog title="同步历史" close={close}>
      <div className="row split">
        <small>最近 20 次同步</small>
        <button onClick={() => q.refetch()}>刷新</button>
      </div>
      <State q={q} />
      {q.data?.map((r) => (
        <Result key={r.id} run={r} />
      ))}
      {q.data && !q.data.length && <p>尚未开始同步。</p>}
    </Dialog>
  )
}
function Settings({ source, root, close }: { source: Source | null; root: string; close: () => void }) {
  const [minutes, set] = useState(source?.intervalMinutes || 0),
    [kind, choose] = useState(source?.kind || 'urls'),
    [busy, wait] = useState(false),
    [error, fail] = useState('')
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const f = new FormData(e.currentTarget)
    const body = {
      kind,
      intervalMinutes: minutes,
      name: String(f.get('name')).trim(),
      addresses: String(f.get('addresses')).trim(),
      paused: !!minutes && f.has('paused'),
    }
    if (!body.name || !body.addresses) return fail('请填写名称和地址')
    if (
      source &&
      (body.kind !== source.kind || body.addresses !== source.addresses) &&
      !confirm('变更来源后，后续同步可能归档原地址的文档。继续保存？')
    )
      return
    wait(true)
    fail('')
    try {
      await api(source ? root + '/' + enc(source.id) : root, source ? 'PUT' : 'POST', body)
      refresh(root)
      close()
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <Dialog title={source ? '编辑数据源' : '新建数据源'} close={() => !busy && close()}>
      <form onSubmit={save}>
        <label>
          数据源名称
          <input name="name" required maxLength={100} defaultValue={source?.name} />
        </label>
        <label>
          类型
          <select value={kind} onChange={(e) => choose(e.target.value as Source['kind'])}>
            <option value="urls">网页列表</option>
            <option value="feed">RSS / Atom 订阅</option>
          </select>
        </label>
        <label>
          {kind === 'feed' ? '一个订阅地址' : '网页地址，每行一个，最多 50 个'}
          <textarea
            className="addresses"
            rows={4}
            required
            name="addresses"
            maxLength={52000}
            defaultValue={source?.addresses}
          />
        </label>
        <small>使用公开的 HTTP 或 HTTPS 地址，不要填写凭据或访问令牌。</small>
        <label>
          同步频率
          <select value={minutes} onChange={(e) => set(Number(e.target.value))}>
            {Object.entries(frequencies).map(([n, label]) => (
              <option key={n} value={n}>
                {label}
              </option>
            ))}
          </select>
        </label>
        {!!minutes && (
          <label className="check">
            <input name="paused" type="checkbox" defaultChecked={source?.paused} />
            暂停自动同步
          </label>
        )}
        {!source && <p>创建后会立即执行首次同步。暂停仅影响后续定时同步。</p>}
        <ErrorText value={error} />
        <div className="row end">
          <button className="primary" disabled={busy}>
            保存数据源
          </button>
        </div>
      </form>
    </Dialog>
  )
}
export default function Sources() {
  const { kb = '' } = useParams(),
    root = base + '/' + enc(kb) + '/data-sources'
  const q = useData<Source[]>(root),
    [editing, set] = useState<Source | null>(),
    [history, show] = useState('')
  useSyncRefresh(!q.error && !!q.data?.some((x) => active(x.latestRun)), q.refetch)
  return (
    <main className="page admin">
      <Link className="back" to={'/knowledge/' + enc(kb)}>
        <ArrowLeft />
        返回文档
      </Link>
      <PageTitle title="数据源" note="为当前知识库导入网页或订阅更新。" refresh={() => refresh(root)}>
        <button className="primary" onClick={() => set(null)}>
          <Plus />
          新建数据源
        </button>
      </PageTitle>
      <State q={q} />
      {q.data &&
        !q.error &&
        q.data.map((x) => {
          const path = root + '/' + enc(x.id),
            busy = active(x.latestRun)
          return (
            <section key={x.id}>
              <div className="row split">
                <h2>{x.name}</h2>
                <small>
                  {x.kind === 'feed' ? '订阅' : '网页列表'} ·{' '}
                  {x.paused ? '已暂停' : frequencies[x.intervalMinutes]}{' '}
                  {x.nextSyncAt && ' · 下次 ' + date(x.nextSyncAt)}
                </small>
              </div>
              <details>
                <summary>来源地址</summary>
                <pre>{x.addresses}</pre>
              </details>
              {x.latestRun ? <Result run={x.latestRun} /> : <p>尚未同步。</p>}
              <div className="row operations">
                <Action
                  title="立即同步"
                  disabled={busy}
                  confirm={'从「' + x.name + '」获取最新资料并更新本库文档？'}
                  run={async () => {
                    await api(path + '/sync', 'POST')
                    await refresh(root)
                  }}
                />
                <button onClick={() => show(path)}>同步历史</button>
                <button disabled={busy} onClick={() => set(x)}>
                  编辑
                </button>
                <Action
                  danger
                  disabled={busy}
                  title="删除"
                  confirm={'删除「' + x.name + '」并归档关联文档？这会影响后续检索。'}
                  run={async () => {
                    await api(path, 'DELETE')
                    await reload()
                  }}
                />
              </div>
            </section>
          )
        })}
      {q.data && !q.data.length && <p className="empty">本库尚未配置数据源。</p>}
      {editing !== undefined && <Settings source={editing} root={root} close={() => set(undefined)} />}
      {history && <History path={history} close={() => show('')} />}
    </main>
  )
}
