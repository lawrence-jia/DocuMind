import { it, expect } from 'vitest'
import { problem, request } from './request'
const draft = { question: ' 请核对 ', ids: ['1'], attachments: [], direct: false }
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
  const file = { name: '附件', id: '2', status: 'ready' }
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
      attachments: [{ id: 'attachment', name: 'note.txt', status: 'ready' }],
    }),
  ).toThrow('需要选择知识库')
})
