import { ApiError, parse, send, message } from './http'
interface Meta {
  taskId?: string
  conversationId?: string
  messageId?: string
}
export type Stream<T = unknown> = Meta & {
  text: string
  sources: T[]
  sequence: number
  status: string
  stage?: string
  error?: string
}
export const initial = <T>(): Stream<T> => ({ text: '', sources: [], sequence: 0, status: 'running' })
type Payload<T> = Meta & {
  type?: string
  status?: string
  stage?: string
  delta?: string
  sequence?: number
  sources?: T[]
  error?: string
  content?: string
}
function withMeta<T>(state: Stream<T>, meta: Meta): Stream<T> {
  return {
    ...state,
    taskId: meta.taskId ?? state.taskId,
    conversationId: meta.conversationId ?? state.conversationId,
    messageId: meta.messageId ?? state.messageId,
  }
}
export function reduce<T>(s: Stream<T>, name: string, p: Payload<T>): Stream<T> {
  if (s.status !== 'running' || (s.taskId && p.taskId && p.taskId !== s.taskId)) return s
  switch (name) {
    case 'meta':
      return withMeta(s, p)
    case 'progress':
      return { ...s, stage: p.stage }
    case 'sources':
      return { ...s, sources: p.sources ?? [] }
    case 'snapshot':
      // The server replays persisted terminal answers with a fresh sequence of 1.
      return { ...s, text: p.content ?? '', sequence: p.sequence ?? 0 }
    case 'message':
      if (p.type !== 'response' || !p.delta) return s
      return p.sequence != null && p.sequence <= s.sequence
        ? s
        : { ...s, text: s.text + p.delta, sequence: p.sequence ?? s.sequence + 1 }
    case 'replaced':
      return { ...s, status: 'replaced' }
    case 'cancel':
      return { ...withMeta(s, p), status: 'cancelled' }
    case 'error':
      return { ...s, status: 'error', error: p.error || '本轮未完成' }
    case 'finish':
      return {
        ...withMeta(s, p),
        status: p.status && p.status.toUpperCase() !== 'SUCCESS' ? p.status.toLowerCase() : 'done',
      }
    default:
      return s
  }
}
export async function frames(
  r: ReadableStream<Uint8Array>,
  receive: (name: string, payload: string) => boolean,
) {
  const reader = r.getReader(),
    decoder = new TextDecoder()
  let rest = '',
    name = '',
    data: string[] = []
  try {
    while (true) {
      const part = await reader.read()
      rest += part.done ? '\n\n' : decoder.decode(part.value, { stream: true })
      let pos: number
      while ((pos = rest.indexOf('\n')) !== -1) {
        const line = rest.slice(0, pos).replace(/\r$/, '')
        rest = rest.slice(pos + 1)
        if (!line) {
          if (data.length && !receive(name || 'message', data.join('\n'))) return
          data = []
          name = ''
        } else if (line.startsWith('event:')) name = line.slice(6).trim()
        else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
      }
      if (part.done) return
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}
export async function stream<T>(
  start: string,
  resume: string,
  request: unknown,
  signal: AbortSignal,
  update: (s: Stream<T>) => void,
  previous?: Stream<T>,
) {
  let state: Stream<T> = { ...(previous || initial<T>()), status: 'running', error: undefined }
  const publish = () => {
    if (!signal.aborted) update(state)
  }
  publish()
  for (let attempt = 0; attempt < 3 && !signal.aborted; attempt++) {
    try {
      const res = state.taskId
        ? await send(resume + '?taskId=' + encodeURIComponent(state.taskId), 'GET', undefined, signal)
        : await send(start, 'POST', request, signal)
      if (!res.ok || !res.body || !res.headers.get('content-type')?.includes('text/event-stream')) {
        await parse(res)
        throw new Error('服务没有返回事件流')
      }
      await frames(res.body, (name, data) => {
        if (signal.aborted) return false
        state = reduce(state, name, JSON.parse(data))
        publish()
        return state.status === 'running'
      })
      if (state.status !== 'running' || signal.aborted) return
      throw new Error('连接已断开')
    } catch (e) {
      if (signal.aborted) return
      if (e instanceof ApiError && e.code === 'RAG_REQUEST_EXISTS' && !state.taskId) {
        const registration = e.data as Meta | null
        if (registration?.taskId) state = withMeta(state, registration)
      } else if (e instanceof ApiError && e.status < 500) {
        state = { ...state, status: 'error', error: e.message }
        publish()
        return
      }
      if (!state.taskId || attempt === 2) {
        state = { ...state, status: 'offline', error: message(e) }
        publish()
        return
      }
      state = { ...state, stage: 'reconnecting' }
      publish()
      await new Promise((r) => setTimeout(r, 600 * 2 ** attempt))
    }
  }
}
