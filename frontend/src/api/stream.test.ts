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
  s = reduce(s, 'message', { type: 'response', delta: 'A', sequence: 1 })
  s = reduce(s, 'snapshot', { content: 'B', sequence: 2 })
  expect(reduce(s, 'message', { type: 'response', delta: 'C', sequence: 2 })).toBe(s)
  expect(reduce(s, 'cancel', { taskId: '2' })).toBe(s)
  s = reduce(s, 'replaced', {})
  expect(reduce(s, 'message', { type: 'response', delta: 'X' })).toMatchObject({
    text: 'B',
    status: 'replaced',
    sources: [2],
  })
})

it('uses only a matching terminal event and keeps partial output for cancellation or failure', () => {
  const state = reduce(reduce(initial(), 'meta', { taskId: 'run' }), 'message', {
    type: 'response',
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
  expect(reduce(state, 'cancel', { messageId: 'result', status: 'CANCELLED' })).toMatchObject({
    status: 'cancelled', messageId: 'result', text: '部分内容',
  })
})

it('displays only response deltas and lets a final replay restart numbering', () => {
  const state = reduce(initial(), 'message', { type: 'response', delta: '部分', sequence: 8 })
  expect(state.text).toBe('部分')
  expect(reduce(state, 'message', { type: 'other', delta: '忽略', sequence: 9 })).toBe(state)
  const replay = reduce(state, 'snapshot', { sequence: 1, content: '最终内容' })
  expect(replay).toMatchObject({ text: '最终内容', sequence: 1 })
})
