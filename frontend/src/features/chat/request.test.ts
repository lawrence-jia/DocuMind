import { it, expect } from 'vitest'
import { problem, request } from './request'
const draft = { question: ' 请核对 ', ids: ['1'], attachments: [], direct: false }
const file = {
  name: 'note.txt', id: '2', status: 'ready', kind: 'document' as const, size: 1, url: 'resource://test',
}
it('keeps the original question, omits conversationId on first use and generates a fresh request key', () => {
  const sent = request(draft)
  expect(sent.question).toBe(draft.question)
  expect(JSON.parse(JSON.stringify(sent))).not.toHaveProperty('conversationId')
  expect(request(draft, '2').conversationId).toBe('2')
  expect(request(draft).requestId).not.toBe(sent.requestId)
})
it('uses Unicode code points and validates scope and attachments before sending', () => {
  expect(problem({ ...draft, question: '📘'.repeat(2000) })).toBe('')
  expect(problem({ ...draft, question: '📘'.repeat(2001) })).toBeTruthy()
  expect(() => request({ ...draft, ids: [] })).toThrow()
  expect(() => request({ ...draft, ids: Array(7).fill('1') })).toThrow()
  expect(() => request({ ...draft, direct: true })).toThrow()
  expect(request({ ...draft, direct: true, ids: [] }).directChat).toBe(true)
  expect(request({ ...draft, ids: [], attachments: [file] }).attachmentIds).toEqual(['2'])
  expect(() => request({ ...draft, attachments: [{ ...file, status: 'failed' }] })).toThrow()
  expect(() => request({ ...draft, attachments: Array(6).fill(file) })).toThrow()
})

it('keeps quick requests compatible and requires a KB for agent tools', () => {
  expect(JSON.parse(JSON.stringify(request({ ...draft, mode: 'QUICK' })))).not.toHaveProperty(
    'mode',
  )
  expect(request({ ...draft, mode: 'AGENT' }, 'conversation')).toMatchObject({
    mode: 'AGENT',
    conversationId: 'conversation',
    kbIds: ['1'],
  })
  expect(() => request({ ...draft, mode: 'AGENT', ids: [], direct: true })).toThrow(
    '需要选择知识库',
  )
  expect(() =>
    request({
      ...draft,
      mode: 'AGENT',
      ids: [],
      attachments: [file],
    }),
  ).toThrow('需要选择知识库')
})
it('checks expiry, duplicate IDs and the combined image limit without counting documents', () => {
  const a = { ...file, id: 'a', kind: 'image' as const, size: 10 * 1024 * 1024 }
  const b = { ...a, id: 'b' }
  expect(problem({ ...draft, attachments: [a, b, file] })).toBe('')
  expect(problem({ ...draft, attachments: [a, b, { ...a, id: 'c', size: 1 }] })).toContain('20 MB')
  expect(problem({ ...draft, attachments: [file, file] })).toContain('重复')
  expect(problem({ ...draft, attachments: [{ ...file, expiresAt: Date.now() - 1 }] })).toContain('过期')
})
it('allows longer Agent input without changing the quick retrieval limit', () => {
  const agent = { ...draft, mode: 'AGENT' as const, question: '📘'.repeat(8000) }
  expect(problem(agent)).toBe('')
  expect(problem({ ...agent, question: agent.question + 'x' })).toContain('8000')
  expect(problem({ ...draft, question: agent.question })).toContain('2000')
})
