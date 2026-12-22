import { useState, useEffect } from 'react'
import { Link, useParams, useLocation } from 'react-router-dom'
import { ArrowLeft, Upload, FileText, RefreshCw } from 'lucide-react'
import { api, useData, enc, message, date } from '../../api/http'
import type { Document, Page, Library } from '../../api/types'
import { Action, State, Dialog, Pager, ErrorText } from '../../ui/Common'
import { base, reload, useFilters, SearchBox } from '../knowledge/Knowledge'
interface Capabilities {
  rules: Record<string, string>
  engines: {
    name: string
    description: string
    available: boolean
    file_types: string[]
    unavailable_reason?: string
  }[]
}
interface Quota {
  quotaBytes: number
  usedBytes: number
  reservedBytes: number
}
interface Item {
  file: File
  result?: Document
  error?: string
  busy?: boolean
}
const labels: Record<string, string> = {
  pending: '待处理',
  running: '处理中',
  finalizing: '收尾中',
  completed: '已完成',
  cancelled: '已取消',
  success: '已成功',
  failed: '处理失败',
}
export const active = (s: string) => ['running', 'finalizing'].includes(s)
export const available = (d: Document) =>
  !!d.enabled &&
  !!d.publishedParseVersion &&
  d.chunkCount > 0 &&
  ['completed', 'success'].includes(d.status) &&
  (!d.lifecycleStatus || d.lifecycleStatus.toLowerCase() === 'active')
export function Status({ d }: { d: Document }) {
  return (
    <span className={'status ' + (available(d) ? 'ready' : d.status)}>
      {labels[d.status] || d.status} · {d.enabled ? (available(d) ? '可检索' : '已启用') : '已停用'}
    </span>
  )
}
export const docPath = (id: string) => base + '/docs/' + enc(id)
function UploadFiles({ path, close }: { path: string; close: () => void }) {
  const caps = useData<Capabilities>(base + '/docs/parsing-capabilities'),
    quota = useData<Quota>(base + '/storage-quota')
  const [items, set] = useState<Item[]>([]),
    [busy, wait] = useState(false),
    [choice, choose] = useState(''),
    [strategy, pick] = useState('auto')
  const strategies = useData<{ value: string; label: string }[]>(base + '/chunk-strategies')
  const engines = caps.data?.engines.filter((e) => e.available) ?? []
  const formats = [
    ...new Set(
      engines.flatMap((e) =>
        e.file_types.filter((type) => {
          const rule = caps.data?.rules?.[type]
          return rule ? rule === e.name : e.name === 'simple' || e.name === 'builtin'
        }),
      ),
    ),
  ]
  const engine = choice && choice !== 'auto'
    ? engines.find((e) => e.name === choice)
    : formats.length
      ? { name: 'auto', file_types: formats }
      : engines[0]
  async function upload() {
    if (!engine || busy) return
    wait(true)
    for (const item of items.filter((i) => !i.result)) {
      const update = (values: Partial<Item>) =>
        set((prev) => prev.map((i) => (i.file === item.file ? { ...i, ...values } : i)))
      update({ busy: true, error: '' })
      try {
        const body = new FormData()
        body.append('file', item.file)
        body.append('sourceType', 'file')
        body.append('parserEngine', engine.name)
        body.append('chunkStrategy', strategy)
        const result = await api<Document>(path + '/upload', 'POST', body)
        update({ result, busy: false })
      } catch (e) {
        update({ error: message(e), busy: false })
      }
    }
    wait(false)
    await reload()
  }
  return (
    <Dialog title="上传文档" close={() => !busy && close()}>
      <State q={caps} />
      <State q={quota} />
      <State q={strategies} />
      {quota.data && (
        <p>
          索引已使用 {(quota.data.usedBytes / 1048576).toFixed(2)} MiB
          {quota.data.reservedBytes > 0 && '，已预留 ' + (quota.data.reservedBytes / 1048576).toFixed(2) + ' MiB'}
          {quota.data.quotaBytes > 0 && '，总配额 ' + (quota.data.quotaBytes / 1048576).toFixed(1) + ' MiB'}
        </p>
      )}
      {caps.data && (
        <label>
          解析引擎
          <select disabled={busy} value={engine?.name || ''} onChange={(e) => choose(e.target.value)}>
            {formats.length > 0 && <option value="auto">自动选择（按文件格式）</option>}
            {caps.data.engines.map((e) => (
              <option disabled={!e.available} key={e.name} value={e.name}>
                {e.description || e.name}
                {!e.available ? ' · ' + (e.unavailable_reason || '暂不可用') : ''}
              </option>
            ))}
          </select>
        </label>
      )}
      {engine ? (
        <>
          <small>支持 {engine.file_types.join('、')}</small>
          <label>
            切分策略
            <select disabled={busy} value={strategy} onChange={(e) => pick(e.target.value)}>
              {strategies.data?.map((s) => (
                <option key={s.value} value={s.value}>
                  {s.label}
                </option>
              ))}
            </select>
          </label>
          <label>
            选择文件
            <input
              type="file"
              multiple
              disabled={busy}
              accept={engine.file_types.map((x) => '.' + x).join(',')}
              onChange={(e) => set(Array.from(e.target.files || [], (file) => ({ file })))}
            />
          </label>
        </>
      ) : (
        caps.data && <p>当前没有可用的解析引擎。</p>
      )}
      {items.map((i, n) => (
        <div className="item" key={n}>
          {i.file.name} ·{' '}
          {i.busy
            ? '传输中'
            : i.result
              ? '已上传，' + (labels[i.result.status] || i.result.status)
              : i.error
                ? '上传失败'
                : '等待上传'}
          <ErrorText value={i.error} />
        </div>
      ))}
      <div className="row end">
        <button disabled={busy} onClick={close}>
          关闭
        </button>
        <button
          className="primary"
          disabled={
            !engine || !quota.data || !strategies.data?.some((s) => s.value === strategy) ||
            busy || !items.some((i) => !i.result)
          }
          onClick={upload}
        >
          {items.some((i) => i.error) ? '重试失败项' : '开始上传'}
        </button>
      </div>
    </Dialog>
  )
}
export default function Documents({ size }: { size: number }) {
  const { kb = '' } = useParams(),
    path = base + '/' + enc(kb),
    { page, keyword, change } = useFilters(),
    loc = useLocation()
  const lib = useData<Library>(path),
    docs = useData<Page<Document>>(
      path + '/docs?current=' + page + '&size=' + size + '&keyword=' + enc(keyword),
    )
  const [open, show] = useState(false),
    [ids, set] = useState<string[]>([]),
    [error, fail] = useState('')
  useEffect(() => {
    set([])
    fail('')
  }, [page, keyword, kb])
  const selected = docs.data?.records.filter((d) => ids.includes(d.id)) || []
  const processing = selected.some((d) => active(d.status))
  const hasDisabled = selected.some((d) => !d.enabled)
  async function batch(action: string) {
    const errors: string[] = [],
      failed: string[] = []
    for (const d of selected) {
      try {
        const remove = action === '删除',
          chunk = action === '重新分块'
        await api(
          docPath(d.id) + (remove ? '' : chunk ? '/chunk' : '/enable?value=' + (action === '启用')),
          remove ? 'DELETE' : chunk ? 'POST' : 'PATCH',
        )
      } catch (e) {
        errors.push(d.docName + ' · ' + message(e))
        failed.push(d.id)
      }
    }
    set(failed)
    fail(errors.join('，'))
    await reload()
  }
  return (
    <main className="page">
      <Link className="back" to="/knowledge">
        <ArrowLeft />
        所有知识库
      </Link>
      <State q={lib} />
      <div className="row split">
        <h1>{lib.data?.name}</h1>
        <div className="row">
          <Link to={'/knowledge/' + enc(kb) + '/sources'}>数据源</Link>
          <button
            className="primary"
            disabled={lib.data?.initStatus !== 'ready'}
            onClick={() => show(true)}
          >
            <Upload />
            上传文档
          </button>
        </div>
      </div>
      <ErrorText value={lib.data?.initError} />
      <div className="row split toolbar">
        <SearchBox keyword={keyword} hint="搜索本库文档" change={change} />
        <button aria-label="刷新" className="icon" onClick={reload}>
          <RefreshCw />
        </button>
      </div>
      {!!selected.length && (
        <div className="row">
          已选 {selected.length} 项
          {['启用', '停用', '重新分块', '删除'].map((action) => (
            <Action
              key={action}
              title={action}
              disabled={action !== '删除' && (processing || (action === '重新分块' && hasDisabled))}
              danger={action === '删除'}
              confirm={action + '以下文档？' + selected.map((d) => d.docName).join('、')}
              run={() => batch(action)}
            />
          ))}
          {processing ? (
            <small>请等待处理完成后再启停或分块。</small>
          ) : hasDisabled && <small>请先启用所选文档再重新分块。</small>}
        </div>
      )}
      <State q={docs} />
      <ErrorText value={error} />
      {docs.data && (
        <>
          <div className="table">
            {docs.data.records.map((d) => (
              <div className="line" key={d.id}>
                <input
                  type="checkbox"
                  aria-label={'选择 ' + d.docName}
                  checked={ids.includes(d.id)}
                  onChange={() =>
                    set(ids.includes(d.id) ? ids.filter((i) => i !== d.id) : [...ids, d.id])
                  }
                />
                <Link
                  state={{ back: loc.pathname + loc.search }}
                  to={loc.pathname + '/documents/' + enc(d.id)}
                >
                  <FileText />
                  {d.docName}
                </Link>
                <Status d={d} />
                <small>{d.chunkCount ?? 0} 个分块</small>
                <small>{date(d.updateTime)}</small>
              </div>
            ))}
            {!docs.data.records.length && (
              <p className="empty">{keyword ? '没有匹配的文档。' : '还没有文档，请先上传。'}</p>
            )}
          </div>
          <Pager page={page} size={size} total={docs.data.total} set={change} />
        </>
      )}
      {open && <UploadFiles path={path + '/docs'} close={() => show(false)} />}
    </main>
  )
}
