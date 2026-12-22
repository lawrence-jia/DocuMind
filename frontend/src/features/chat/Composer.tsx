import { useRef, useState } from 'react'
import { Paperclip, ArrowUp, Square, Library, ChevronDown, X, Zap, Waypoints } from 'lucide-react'
import type { AnswerMode, Attachment, Draft, Scope } from '../../api/types'
import { api, enc, message, useData } from '../../api/http'
import { State, Dialog, ErrorText, Resource } from '../../ui/Common'
import { problem } from './request'
function AttachmentPreview({ file, close }: { file: Attachment; close: () => void }) {
  const image = file.kind === 'image'
  const handle = file.url?.match(/^resource:\/\/([\w-]+)$/)?.[1]
  const q = useData<{ markdown: string }>('/chat/attachments/' + enc(file.id) + '/extraction', !image)
  return (
    <Dialog title={file.name} close={close}>
      {image ? (
        handle ? (
          <Resource path={'/resources/' + enc(handle) + '/content'} alt={file.name} />
        ) : (
          <ErrorText value="图片资源不可用" />
        )
      ) : (
        <>
          <State q={q} />
          {q.data && <pre>{q.data.markdown || '未提供提取文本'}</pre>}
        </>
      )}
    </Dialog>
  )
}
interface Props {
  draft: Draft
  edit: (d: Draft) => void
  busy: boolean
  stop?: () => void
  submit: () => void
}
export default function Composer({ draft, edit, busy, stop, submit }: Props) {
  const q = useData<Scope[]>('/rag/knowledge-bases'),
    modes = useData<AnswerMode[]>('/rag/v3/modes'),
    [select, show] = useState(false),
    [filter, find] = useState(''),
    [file, preview] = useState<Attachment>(),
    [uploading, wait] = useState(false),
    [error, fail] = useState('')
  const picker = useRef<HTMLInputElement>(null),
    input = useRef<HTMLTextAreaElement>(null),
    composing = useRef(false)
  const { ids, question, direct, attachments } = draft
  const agent = draft.mode === 'AGENT'
  const enabled = modes.data?.includes('AGENT')
  function choose(mode: AnswerMode) {
    edit({ ...draft, mode, direct: mode === 'QUICK' && direct })
    input.current?.focus()
  }
  async function upload(files: File[]) {
    if (!files.length) return
    if (files.length + attachments.length > 5) {
      fail('每轮最多添加 5 个附件')
      return
    }
    wait(true)
    fail('')
    const next = [...attachments],
      errors = []
    for (const file of files) {
      const limit = file.type.startsWith('image/') ? 10 : 50
      if (!file.size || file.size > limit * 1024 * 1024) {
        errors.push(file.name + ' · 文件不能为空，且不能超过 ' + limit + ' MB')
        continue
      }
      const data = new FormData()
      data.append('file', file)
      try {
        const a = await api<Attachment>('/chat/attachments', 'POST', data)
        next.push(a)
      } catch (e) {
        errors.push(file.name + ' · ' + message(e))
      }
    }
    edit({ ...draft, direct: next.length ? false : direct, attachments: next })
    fail(errors.join('，'))
    wait(false)
  }
  async function remove(a: Attachment) {
    wait(true)
    fail('')
    try {
      await api('/chat/attachments/' + enc(a.id), 'DELETE')
      edit({ ...draft, attachments: attachments.filter((i) => i.id !== a.id) })
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  const scopes = q.data?.filter((k) => k.name.toLowerCase().includes(filter.trim().toLowerCase()))
  const missing = ids.some((id) => q.data && !q.data.some((x) => x.id === id))
  const issue =
      agent && !enabled
        ? '智能推理暂不可用，请切换至快速回答'
        : missing
          ? '知识库已不可用，请重新选择资料'
          : problem(draft),
    locked = busy || uploading
  function sendQuestion() {
    if (locked || issue) return
    // A temporary attachment can expire while the composer is idle.
    const current = problem(draft)
    if (current) return fail(current)
    submit()
  }
  function hint() {
    if (uploading) return '附件上传中…'
    if ((question && issue) || (agent && !enabled)) return issue
    if (agent) return ids.length ? '按需补查资料，核对来源后回答' : '请选择知识库，可同时添加附件'
    return direct ? '直接对话不检索资料 · Enter 发送' : 'Enter 发送 · Shift + Enter 换行'
  }
  return (
    <div className="compose">
      <div className="paper">
        {(enabled || agent) && (
          <div className="answer-mode" role="group" aria-label="问答模式">
            <button aria-pressed={!agent} disabled={locked} onClick={() => choose('QUICK')}>
              <Zap /> 快速回答
            </button>
            <button
              aria-pressed={agent}
              disabled={locked || !enabled}
              onClick={() => choose('AGENT')}
            >
              <Waypoints /> 智能推理
            </button>
          </div>
        )}
        {attachments.length > 0 && (
          <div className="row">
            {attachments.map((a) => (
              <div className="chip" key={a.id}>
                <button disabled={a.status !== 'ready'} onClick={() => preview(a)}>
                  {a.name} {a.status !== 'ready' && (a.errorMessage || a.status)}
                </button>
                <button
                  className="icon"
                  disabled={locked}
                  aria-label={'移除 ' + a.name}
                  onClick={() => remove(a)}
                >
                  <X />
                </button>
              </div>
            ))}
          </div>
        )}
        <textarea
          aria-label="问题"
          ref={input}
          rows={2}
          placeholder={
            agent
              ? '例如，对比两份文档中不同的生效条件…'
              : direct
                ? '输入问题…'
                : '输入问题，或添加附件进行提问…'
          }
          value={question}
          disabled={locked}
          onChange={(e) => edit({ ...draft, question: e.target.value })}
          onCompositionStart={() => (composing.current = true)}
          onCompositionEnd={() => (composing.current = false)}
          onKeyDown={(e) => {
            if (
              e.key === 'Enter' &&
              !e.shiftKey &&
              !composing.current &&
              !e.nativeEvent.isComposing &&
              e.keyCode !== 229
            ) {
              e.preventDefault()
              sendQuestion()
            }
          }}
        />
        <div className="controls row">
          <button
            disabled={locked}
            className="scope"
            onClick={() => {
              find('')
              show(true)
              q.refetch()
            }}
          >
            <Library />
            <span>
              {direct
                ? '知识库'
                : ids.length
                  ? ids.map((id) => q.data?.find((x) => x.id === id)?.name || id).join('、')
                  : attachments.length
                    ? '仅使用附件'
                    : '选择知识库'}
            </span>
            <ChevronDown />
          </button>
          {!agent && !ids.length && !attachments.length && (
            <button
              className="direct"
              aria-pressed={direct}
              title="直接向模型提问，不使用资料"
              disabled={locked}
              onClick={() => {
                edit({ ...draft, direct: !direct })
                input.current?.focus()
              }}
            >
              直接对话
            </button>
          )}
          <input
            hidden
            multiple
            type="file"
            ref={picker}
            onChange={(e) => {
              upload(Array.from(e.target.files || []))
              e.target.value = ''
            }}
          />
          <button
            className="icon"
            disabled={locked || attachments.length >= 5}
            title="添加附件"
            aria-label="添加附件"
            onClick={() => picker.current?.click()}
          >
            <Paperclip />
          </button>
          {busy ? (
            <button
              className="send"
              aria-label="停止"
              title="停止生成"
              disabled={!stop}
              onClick={stop}
            >
              <Square />
            </button>
          ) : (
            <button
              className="send"
              aria-label="发送"
              title={issue || '发送'}
              disabled={!!issue || uploading}
              onClick={sendQuestion}
            >
              <ArrowUp />
            </button>
          )}
        </div>
      </div>
      <ErrorText value={error} />
      <small>{hint()}</small>
      {file && <AttachmentPreview file={file} close={() => preview(undefined)} />}
      {select && (
        <Dialog title="本轮资料" close={() => show(false)}>
          <p>
            {agent
              ? '选择 1 至 6 个知识库，推理仅在选定范围内检索。'
              : '最多选择 6 个知识库，也可仅使用附件。'}
          </p>
          <State q={q} />
          {q.data && q.data.length > 6 && (
            <input
              className="scope-filter"
              type="search"
              value={filter}
              placeholder="按名称筛选知识库"
              aria-label="按名称筛选知识库"
              onChange={(e) => find(e.target.value)}
            />
          )}
          {!!ids.length && (
            <div className="row split">
              <small>已选 {ids.length} / 6</small>
              <button onClick={() => edit({ ...draft, ids: [] })}>清除已选范围</button>
            </div>
          )}
          {!!q.data?.length && scopes?.length === 0 && <p>没有匹配的知识库。</p>}
          {scopes?.map((k) => (
            <label className="check" key={k.id}>
              <input
                type="checkbox"
                disabled={ids.length === 6 && !ids.includes(k.id)}
                checked={ids.includes(k.id)}
                onChange={() =>
                  edit({
                    ...draft,
                    direct: false,
                    ids: ids.includes(k.id) ? ids.filter((x) => x !== k.id) : [...ids, k.id],
                  })
                }
              />
              {k.name}
            </label>
          ))}
          {q.data && !q.data.length && (
            <p>
              {agent
                ? '暂无可用知识库，请切换至快速回答。'
                : '暂无可访问的知识库，可添加附件或直接对话。'}
            </p>
          )}
          {!agent && (
            <label className="check">
              <input
                type="checkbox"
                disabled={!!attachments.length}
                checked={direct}
                onChange={() => edit({ ...draft, ids: [], direct: !direct })}
              />
              直接对话，不检索资料
            </label>
          )}
          <div className="row end">
            <button
              className="primary"
              onClick={() => {
                show(false)
                setTimeout(() => input.current?.focus(), 0)
              }}
            >
              完成
            </button>
          </div>
        </Dialog>
      )}
    </div>
  )
}
