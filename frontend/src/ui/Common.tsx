import { useEffect, useState, useRef, type ReactNode } from 'react'
import { X, ChevronLeft, ChevronRight } from 'lucide-react'
import { ApiError, message, send, parse } from '../api/http'
export function Brand() {
  return (
    <b className="brand">
      <svg viewBox="0 0 40 40" fill="none" aria-hidden>
        <path
          d="M3 7c7 .1 11 2.3 15 6v22c-4-4-8-6-15-6zm34 0c-7 .1-11 2.3-15 6v22c4-4 8-6 15-6z"
          fill="currentColor"
        />
        <path d="M20 10Q22 3 31 2Q28 7 20 10" fill="#a3b876" />
      </svg>
      DocuMind
    </b>
  )
}
export function ErrorText({ value }: { value: unknown }) {
  return value ? <div role="alert">{typeof value === 'string' ? value : message(value)}</div> : null
}
export function State({ q }: { q: { isLoading: boolean; error: unknown; refetch: () => unknown } }) {
  return q.isLoading ? (
    <p role="status">读取中…</p>
  ) : q.error ? (
    <div>
      <ErrorText value={q.error} />
      <button onClick={() => q.refetch()}>重试</button>
    </div>
  ) : null
}
export function Dialog({
  title,
  close,
  children,
  side = false,
}: {
  title: string
  close: () => void
  children: ReactNode
  side?: boolean
}) {
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const d = ref.current!,
      el = document.activeElement
    d.showModal()
    return () => {
      d.close()
      if (el instanceof HTMLElement) el.focus({ preventScroll: true })
    }
  }, [])
  return (
    <dialog
      ref={ref}
      className={side ? 'side' : ''}
      aria-label={title}
      onCancel={(e) => {
        e.preventDefault()
        close()
      }}
    >
      <div className="row split">
        <h2>{title}</h2>
        <button className="icon" aria-label="关闭" onClick={close}>
          <X />
        </button>
      </div>
      {children}
    </dialog>
  )
}
export function Action({
  title,
  confirm,
  run,
  danger,
  disabled,
}: {
  title: string
  confirm?: ReactNode
  run: () => Promise<unknown>
  danger?: boolean
  disabled?: boolean
}) {
  const [open, show] = useState(false),
    [busy, set] = useState(false),
    [error, fail] = useState('')
  async function submit() {
    if (busy) return
    set(true)
    fail('')
    try {
      await run()
      show(false)
    } catch (e) {
      fail(message(e))
    } finally {
      set(false)
    }
  }
  return (
    <>
      <button
        className={danger ? 'danger' : ''}
        disabled={disabled || busy}
        onClick={() => {
          fail('')
          if (confirm) show(true)
          else submit()
        }}
      >
        {busy ? '处理中…' : title}
      </button>
      {open ? (
        <Dialog title={title} close={() => !busy && show(false)}>
          <div className="review">{confirm}</div>
          <ErrorText value={error} />
          <div className="row end">
            <button disabled={busy} onClick={() => show(false)}>
              取消
            </button>
            <button className={danger ? 'danger' : 'primary'} disabled={busy} onClick={submit}>
              确认{title}
            </button>
          </div>
        </Dialog>
      ) : (
        <ErrorText value={error} />
      )}
    </>
  )
}
export function Pager({
  page,
  set,
  total,
  size,
}: {
  page: number
  set: (v: number) => void
  total: number
  size: number
}) {
  return (
    <div className="row end">
      <small>共 {total} 项</small>
      <button className="icon" aria-label="上一页" disabled={page <= 1} onClick={() => set(page - 1)}>
        <ChevronLeft />
      </button>
      {page}
      <button
        className="icon"
        aria-label="下一页"
        disabled={page * size >= total}
        onClick={() => set(page + 1)}
      >
        <ChevronRight />
      </button>
    </div>
  )
}
export function Resource({ path, alt }: { path: string; alt: string }) {
  const [url, set] = useState(''),
    [error, fail] = useState('')
  useEffect(() => {
    let object = ''
    const c = new AbortController()
    async function read() {
      const res = await send(path, 'GET', undefined, c.signal)
      if (!res.ok || !res.headers.get('content-type')?.startsWith('image/')) {
        await parse(res)
        throw Error('无法预览该资源')
      }
      const blob = await res.blob()
      if (!c.signal.aborted) {
        object = URL.createObjectURL(blob)
        set(object)
      }
    }
    read().catch((e) => {
      if (!c.signal.aborted)
        fail(e instanceof ApiError && e.status === 404 ? '原文已删除或版本已失效。' : message(e))
    })
    return () => {
      c.abort()
      URL.revokeObjectURL(object)
    }
  }, [path])
  if (error) return <ErrorText value={error} />
  return url ? <img src={url} alt={alt} /> : <small>加载中…</small>
}
