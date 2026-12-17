import { useState, type ReactNode } from 'react'
import { Check, Copy, RotateCw } from 'lucide-react'
import { useSearchParams } from 'react-router-dom'
export function PageTitle({
  title,
  note,
  children,
  refresh,
}: {
  title: string
  note?: string
  children?: ReactNode
  refresh?: () => unknown
}) {
  return (
    <div className="row split admin-title">
      <div>
        <h1>{title}</h1>
        {note && <p>{note}</p>}
      </div>
      <div className="row">
        {children}
        {refresh && (
          <button onClick={() => refresh()} aria-label="刷新" title="刷新">
            <RotateCw />
          </button>
        )}
      </div>
    </div>
  )
}
export function Identifier({ value }: { value?: string }) {
  const [copied, set] = useState('')
  if (!value) return <>—</>
  return (
    <span className="identifier">
      <code>{value}</code>
      <button
        title="复制标识"
        aria-label={'复制 ' + value}
        className="icon"
        onClick={async () => {
          try {
            await navigator.clipboard.writeText(value)
            set('已复制')
          } catch {
            set('请手动复制')
          }
          setTimeout(() => set(''), 1500)
        }}
      >
        {copied ? <Check /> : <Copy />}
        {copied}
      </button>
    </span>
  )
}
export function useListParams(size: number) {
  const [p, set] = useSearchParams()
  const page = Math.max(1, Number.parseInt(p.get('current') || '1') || 1)
  function update(values: Record<string, string>) {
    const next = new URLSearchParams(p)
    next.delete('current')
    for (const [k, v] of Object.entries(values)) {
      if (v) next.set(k, v)
      else next.delete(k)
    }
    set(next)
  }
  function query(keys: string[]) {
    const params = new URLSearchParams({ current: String(page), size: String(size) })
    for (const key of keys) {
      const v = p.get(key)
      if (v) params.set(key, v)
    }
    return params.toString()
  }
  return {
    page,
    change: (v: number) => update({ current: String(v) }),
    p,
    update,
    query,
    reset: () => set({}),
  }
}
const labels: Record<string, string> = {
  QUEUED: '排队中',
  PARTIAL: '部分成功',
  RUNNING: '运行中',
  SUCCESS: '成功',
  FAILED: '失败',
  CANCELLED: '已取消',
  UP: '正常',
  DOWN: '不可用',
  DEGRADED: '部分异常',
  CHECKING: '检查中',
  NOT_CONFIGURED: '未配置',
}
export function Badge({ value }: { value: string }) {
  const key = value?.toUpperCase()
  return <span className={'badge ' + key}>{labels[key] || value || '—'}</span>
}
export function ms(v?: number | null) {
  return v == null ? '—' : v.toLocaleString('zh-CN', { maximumFractionDigits: 1 }) + ' ms'
}
export function Details({ value }: { value: unknown }) {
  if (!value || value === '{}') return null
  let data = value
  if (typeof data === 'string')
    try {
      data = JSON.parse(data)
    } catch {
      /* Text is also valid */
    }
  const text =
    typeof data === 'string'
      ? data
      : JSON.stringify(
          data,
          (key, v) => (/(password|secret|token$|authorization|api.?key)/i.test(key) ? '•••' : v),
          2,
        )
  return <pre>{text}</pre>
}
