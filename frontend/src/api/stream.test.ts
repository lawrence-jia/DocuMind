import { expect, it } from 'vitest'
import { frames, reduce, initial } from './stream'
it('keeps split UTF-8 and multi-line data across arbitrary packet boundaries', async () => {
  const bytes = new TextEncoder().encode(
    'event: message\r\ndata: 你\r\ndata: 好\r\n\r\nevent:finish\ndata:{}\n\n',
  )
  for (const size of [1, 5, 100]) {
    const out: string[] = []
    await frames(
      new ReadableStream({
        start(c) {
          for (let i = 0; i < bytes.length; i += size) c.enqueue(bytes.slice(i, i + size))
          c.close()
        },
      }),
      (name, data) => {
        out.push(name + data)
        return true
      },
    )
    expect(out).toEqual(['message你\n好', 'finish{}'])
  }
})
it('replaces snapshots, keeps sources and ignores late deltas or a different run', () => {
  let s = reduce(initial<number>(), 'meta', { taskId: '1' })
  s = reduce(s, 'sources', { sources: [2] })
  s = reduce(s, 'message', { delta: 'A', sequence: 1 })
  s = reduce(s, 'snapshot', { content: 'B', sequence: 2 })
  expect(reduce(s, 'message', { delta: 'C', sequence: 2 })).toBe(s)
  expect(reduce(s, 'cancel', { taskId: '2' })).toBe(s)
  s = reduce(s, 'replaced', {})
  expect(reduce(s, 'message', { delta: 'X' })).toMatchObject({
    text: 'B',
    status: 'replaced',
    sources: [2],
  })
})

it('uses only a matching terminal event and keeps partial output for cancellation or failure', () => {
  const state = reduce(reduce(initial(), 'meta', { taskId: 'run' }), 'message', {
    sequence: 1,
    delta: '部分内容',
  })
  expect(reduce(state, 'finish', { status: 'SUCCESS' })).toMatchObject({
    status: 'done',
    text: '部分内容',
  })
  expect(reduce(state, 'error', { error: '执行中断' })).toMatchObject({
    error: '执行中断',
    text: '部分内容',
  })
  expect(reduce(state, 'cancel', {})).toMatchObject({ status: 'cancel', text: '部分内容' })
})
