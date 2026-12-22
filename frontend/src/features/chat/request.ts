import type { Draft } from '../../api/types'
export function problem(d: Draft) {
  if (!d.question.trim()) return '输入你的问题'
  const limit = d.mode === 'AGENT' ? 8000 : 2000
  if (Array.from(d.question).length > limit) return `问题不能超过 ${limit} 个字符`
  if (d.ids.length > 6) return '最多选择 6 个知识库'
  if (d.attachments.length > 5) return '最多添加 5 个附件'
  if (new Set(d.attachments.map((a) => a.id)).size !== d.attachments.length) return '请移除重复附件'
  if (d.attachments.some((a) => a.expiresAt != null && new Date(a.expiresAt).getTime() <= Date.now()))
    return '附件已过期，请移除后重新上传'
  if (d.attachments.some((a) => a.status !== 'ready')) return '请先移除不可用的附件'
  const imageBytes = d.attachments.reduce((sum, a) => sum + (a.kind === 'image' ? a.size : 0), 0)
  if (imageBytes > 20 * 1024 * 1024) return '每轮图片总大小不能超过 20 MB'
  if (d.mode === 'AGENT' && (!d.ids.length || d.direct)) return '智能推理需要选择知识库'
  if (d.direct && (d.ids.length || d.attachments.length)) return '直接对话不使用资料'
  if (!d.ids.length && !d.direct && !d.attachments.length) return '请选择知识库、添加附件或开启直接对话'
  return ''
}
export function request(d: Draft, conversationId?: string) {
  const error = problem(d)
  if (error) throw Error(error)
  return {
    question: d.question,
    mode: d.mode === 'AGENT' ? d.mode : undefined,
    kbIds: d.ids,
    attachmentIds: d.attachments.map((a) => a.id),
    directChat: d.direct || undefined,
    conversationId: conversationId || undefined,
    requestId: crypto.randomUUID(),
  }
}
