import { afterEach, expect, it, vi } from 'vitest'
import { stream, type Stream } from './stream'
afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})
const frames = (data: string) =>
  new Response(data, { headers: { 'Content-Type': 'text/event-stream; charset=utf-8' } })
it('recovers only with a known task ID and replaces partial content with the snapshot', async () => {
  vi.useFakeTimers()
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(
      frames('event:meta\ndata:{"taskId":"t1"}\n\nevent:message\ndata:{"type":"response","sequence":1,"delta":"A"}\n\n'),
    )
    .mockResolvedValueOnce(
      frames(
        'event:snapshot\ndata:{"taskId":"t1","sequence":2,"content":"AB"}\n\nevent:finish\ndata:{"status":"SUCCESS"}\n\n',
      ),
    )
  vi.stubGlobal('fetch', fetch)
  const log: Stream[] = []
  const subscription = stream('/ask', '/resume', { requestId: 'x' }, new AbortController().signal, (s) =>
    log.push(s),
  )
  await vi.runAllTimersAsync()
  await subscription
  expect(fetch.mock.calls.map(([url, init]) => [url.split('/').at(-1), init.method])).toEqual([
    ['ask', 'POST'],
    ['resume?taskId=t1', 'GET'],
  ])
  expect(log.at(-1)).toMatchObject({ status: 'done', text: 'AB' })
})
it('does not issue a second POST or reconnect after takeover', async () => {
  const fetch = vi
    .fn()
    .mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce(frames('event:replaced\ndata:{}\n\n'))
  vi.stubGlobal('fetch', fetch)
  const log: Stream[] = []
  for (const status of ['offline', 'replaced']) {
    await stream('/ask', '/resume', {}, new AbortController().signal, (s) => log.push(s))
    expect(log.at(-1)?.status).toBe(status)
  }
  expect(fetch).toHaveBeenCalledTimes(2)
})
it('resumes a registered request after a conflict without posting again', async () => {
  vi.useFakeTimers()
  const data = { taskId: 't', conversationId: 'c', messageId: 'm', created: false, status: 'SUCCESS' }
  const fetch = vi.fn()
    .mockResolvedValueOnce(Response.json({ code: 'RAG_REQUEST_EXISTS', data }, { status: 409 }))
    .mockResolvedValueOnce(frames(
      'event:snapshot\ndata:{"taskId":"t","sequence":1,"content":"已保存"}\n\nevent:finish\ndata:{"status":"SUCCESS"}\n\n',
    ))
  vi.stubGlobal('fetch', fetch)
  const log: Stream[] = []
  const done = stream('/ask', '/resume', {}, new AbortController().signal, (s) => log.push(s))
  await vi.runAllTimersAsync()
  await done
  expect(fetch.mock.calls.map(([url, init]) => [url, init.method])).toEqual([
    ['/api/documind/ask', 'POST'],
    ['/api/documind/resume?taskId=t', 'GET'],
  ])
  expect(log.at(-1)).toMatchObject({ conversationId: 'c', messageId: 'm', status: 'done', text: '已保存' })
  expect(log.at(-1)).not.toHaveProperty('created')
})
