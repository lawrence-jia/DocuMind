import { QueryClient, useQuery } from '@tanstack/react-query'
const base = '/api/documind'
export const cache = new QueryClient({
  defaultOptions: {
    queries: { staleTime: 15000, retry: false, refetchOnWindowFocus: false },
    mutations: { retry: false },
  },
})
export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code = '',
    readonly data?: unknown,
  ) {
    super(message)
  }
}
let token = ''
let lifetime = new AbortController()
export function identify(next: string) {
  lifetime.abort()
  lifetime = new AbortController()
  cache.clear()
  token = next
}
export const enc = encodeURIComponent
export async function send(path: string, method = 'GET', body?: unknown, signal?: AbortSignal) {
  const auth = token,
    session = lifetime.signal
  const form = body instanceof FormData
  const response = await fetch(base + path, {
    method,
    cache: 'no-store',
    credentials: 'omit',
    headers: {
      ...(auth ? { Authorization: auth } : {}),
      ...(!form && body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    body: form ? body : JSON.stringify(body),
    signal: signal ? AbortSignal.any([signal, session]) : session,
  })
  session.throwIfAborted()
  return response
}
export async function parse<T>(r: Response): Promise<T> {
  const json = await r.json().catch(() => null)
  if (r.status === 401 || json?.code === 'A000401') {
    window.dispatchEvent(new Event('expired'))
    throw new ApiError(json?.message || '登录已过期，请重新登录', 401)
  }
  if (!r.ok || !json || String(json.code) !== '0') {
    const denied = r.status === 403 || json?.code === 'A000403'
    throw new ApiError(
      denied
        ? '当前账号无权访问此资源'
        : json?.message ||
            (r.status >= 500 ? '服务暂时无法连接，请检查后端是否启动' : '请求失败，请重试'),
      denied ? 403 : r.status,
      json?.code,
      json?.data,
    )
  }
  return json.data as T
}
export const api = async <T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal) =>
  parse<T>(await send(path, method, body, signal))
export function useData<T>(path: string, enabled = true) {
  return useQuery({
    queryKey: [path],
    enabled,
    queryFn: ({ signal }) => api<T>(path, 'GET', undefined, signal),
  })
}
export function refresh(prefix: string) {
  return cache.invalidateQueries({ predicate: ({ queryKey }) => String(queryKey[0]).startsWith(prefix) })
}
export const message = (e: unknown) => (e instanceof Error ? e.message : '操作未完成')
export const date = (v?: string | number) =>
  v
    ? new Date(v).toLocaleString('zh-CN', {
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
      })
    : '—'
