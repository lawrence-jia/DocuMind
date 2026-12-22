import { useState, useEffect, useRef, useCallback, useLayoutEffect } from 'react'
import { useNavigate, useLocation, useParams } from 'react-router-dom'
import { useInfiniteQuery } from '@tanstack/react-query'
import { Copy, BookOpenText } from 'lucide-react'
import { api, enc, message, refresh } from '../../api/http'
import { initial, stream, type Stream } from '../../api/stream'
import type { Drafts, Draft, Source, Entry } from '../../api/types'
import { State, ErrorText } from '../../ui/Common'
import Composer from './Composer'
import Answer from '../citations/Answer'
import { request } from './request'
const stages: Record<string, string> = {
  plan: '拆解问题',
  research: '查阅资料',
  reason: '分析证据',
  vision: '读取图片',
  understand: '理解问题',
  retrieve: '检索资料',
  answer: '生成回答',
  verify: '核验回答与引用',
  reconnecting: '连接中断，正在恢复',
}
const status: Record<string, string> = {
  offline: '连接中断',
  replaced: '另一页面正在接收这次回答',
  cancelled: '已停止',
  failed: '生成失败',
}
function CopyButton({ label, value }: { label: string; value: string }) {
  const [notice, say] = useState('')
  async function copy() {
    try {
      await navigator.clipboard.writeText(value)
      say('已复制')
    } catch {
      say('请手动复制')
      window.prompt(label, value)
    }
    setTimeout(() => say(''), 1600)
  }
  return (
    <button onClick={copy}>
      <Copy />
      {notice || label}
    </button>
  )
}
function AnswerTools({ text, taskId, failed }: { text: string; taskId?: string; failed: boolean }) {
  if (!text && !(taskId && failed)) return null
  return (
    <div className="row answer-tools">
      {text && <CopyButton label="复制回答" value={text} />}
      {taskId && failed && (
        <>
          <CopyButton label="复制任务 ID" value={taskId} />
          <small>可将任务 ID 提供给管理员排查。</small>
        </>
      )}
    </div>
  )
}
export default function Chat({ drafts }: { drafts: Drafts }) {
  const { id = '' } = useParams(),
    loc = useLocation()
  return (
    <Session
      key={loc.state?.client || id || loc.key}
      client={loc.state?.client || id || loc.key}
      start={id}
      drafts={drafts}
    />
  )
}
function Session({ start, client, drafts }: { start: string; client: string; drafts: Drafts }) {
  const nav = useNavigate(),
    id = useRef(start),
    startId = useRef(start).current
  const [draft, update] = useState<Draft>(
    () => drafts.get(start) ?? { question: '', attachments: [], direct: false, ids: [] },
  )
  const [rows, setRows] = useState<Entry[]>(),
    [live, updateLive] = useState<Stream<Source>>(),
    [error, fail] = useState(''),
    [stopping, stop] = useState(false)
  const history = useInfiniteQuery({
    staleTime: 0,
    queryKey: ['/conversations/' + startId + '/messages'],
    enabled: !!startId && !rows,
    initialPageParam: 1,
    queryFn: ({ pageParam, signal }) =>
      api<Entry[]>(
        '/conversations/' + enc(startId) + '/messages?page=' + pageParam + '&size=50',
        'GET',
        undefined,
        signal,
      ),
    getNextPageParam: (page, pages) => (page.length === 50 ? pages.length + 1 : undefined),
  })
  const list = rows ?? (history.data?.pages.slice().reverse().flat() || [])
  const scroller = useRef<HTMLDivElement>(null),
    follow = useRef(true),
    controller = useRef<AbortController | null>(null),
    body = useRef<ReturnType<typeof request> | undefined>(undefined)
  const original = useRef<Draft | undefined>(undefined)
  const edit = useCallback(
    (d: Draft) => {
      drafts.set(id.current, d)
      update(d)
    },
    [drafts],
  )
  const run = useCallback(
    async (prev?: Stream<Source>) => {
      if (controller.current) return
      if (prev && !prev.taskId && original.current)
        edit({ ...original.current, question: '', attachments: [] })
      const c = new AbortController()
      controller.current = c
      fail('')
      let last: Stream<Source> | undefined
      await stream<Source>(
        '/rag/v3/chat',
        '/rag/v3/resume',
        body.current,
        c.signal,
        (s) => {
          last = s
          if (s.conversationId && !id.current) {
            const current = drafts.get('')
            drafts.delete('')
            id.current = s.conversationId
            if (current) drafts.set(id.current, current)
            nav('/chat/' + enc(id.current), { replace: true, state: { client } })
            refresh('/conversations?')
          }
          updateLive(s)
        },
        prev,
      )
      if (c.signal.aborted) return
      controller.current = null
      stop(false)
      if (last) {
        if (last.status === 'error' && original.current) {
          // Once registered, attachments belong to the saved message and cannot be sent again.
          if (last.taskId) edit({ ...original.current, attachments: [] })
          else {
            edit(original.current)
            setRows((current) => current?.slice(0, -1))
          }
        }
        if (last.status === 'offline' && !last.taskId && original.current) edit(original.current)
        if (!['replaced', 'offline'].includes(last.status)) {
          refresh('/conversations?')
          if (id.current) refresh('/conversations/' + id.current + '/messages')
        }
      }
    },
    [client, drafts, edit, nav],
  )
  useEffect(() => () => controller.current?.abort(), [])
  useEffect(() => {
    if (rows || live || !history.data || history.isFetching) return
    const messages = history.data.pages.slice().reverse().flat(),
      end = messages.at(-1)
    if (end?.taskId && end.status?.toLowerCase() === 'running') {
      setRows(messages.slice(0, -1))
      run({
        ...initial(),
        text: end.content || '',
        taskId: end.taskId,
        messageId: end.id,
        sources: end.sources || [],
      })
    }
  }, [history.data, history.isFetching, run, rows, live])
  useLayoutEffect(() => {
    const el = scroller.current
    if (el && follow.current) el.scrollTop = el.scrollHeight
  }, [list.length, live])
  function submit() {
    if (controller.current || history.isLoading || history.isFetching) return
    if (live?.status === 'offline' && !live.taskId) return run(live)
    body.current = request(draft, id.current)
    original.current = draft
    follow.current = true
    const previous =
      live && (live.text || live.taskId)
        ? [
            {
              id: live.messageId || crypto.randomUUID(),
              role: 'assistant',
              content: live.text,
              taskId: live.taskId,
              status: live.status,
              sources: live.sources,
              errorMessage: live.error,
            },
          ]
        : []
    setRows([
      ...list,
      ...previous,
      {
        role: 'user',
        content: draft.question,
        attachments: draft.attachments,
        id: body.current.requestId,
      },
    ])
    edit({ ...draft, question: '', attachments: [] })
    run()
  }
  async function cancel() {
    stop(true)
    try {
      await api('/rag/v3/stop?taskId=' + enc(live!.taskId!), 'POST')
    } catch (e) {
      stop(false)
      fail(message(e))
    }
  }
  const running = live?.status === 'running',
    interrupted = live?.status === 'offline' || live?.status === 'replaced',
    empty = !list.length && !live && !startId
  function change(d: Draft) {
    if (live?.status === 'offline' && !live.taskId) {
      updateLive(undefined)
      setRows(list.slice(0, -1))
    }
    edit(d)
  }
  const content = (
    <Composer
      draft={draft}
      edit={change}
      busy={running}
      stop={live?.taskId && !stopping ? cancel : undefined}
      submit={submit}
    />
  )
  if (empty)
    return (
      <div className="welcome">
        <div className="greeting">
          <div className="seal">
            <BookOpenText />
          </div>
          <h1>今天想了解什么？</h1>
          <p>
            {draft.mode === 'AGENT'
              ? '适合跨文档比较、核对版本和需要多步查证的问题。'
              : draft.direct
                ? '直接向模型提问，本轮不检索资料。'
                : '选择知识库或添加附件，回答中可回查原文。'}
          </p>
        </div>
        {content}
      </div>
    )
  return (
    <div className="chat">
      <div
        className="scroll"
        ref={scroller}
        onScroll={(e) => {
          const el = e.currentTarget
          follow.current = el.scrollHeight - el.scrollTop - el.clientHeight < 70
        }}
      >
        <div className="transcript">
          <State q={history} />
          {!rows && history.hasNextPage && (
            <button disabled={history.isFetchingNextPage} onClick={() => history.fetchNextPage()}>
              更早的消息
            </button>
          )}
          {list.map((row) =>
            row.role.toLowerCase() === 'user' ? (
              <div key={row.id} className="question">
                {row.content}
                {[...(row.images ?? []), ...(row.attachments ?? [])].map((a) => (
                  <small key={a.id}>{a.name}</small>
                ))}
              </div>
            ) : (
              <article key={row.id}>
                <Answer text={row.content || ''} sources={row.sources || []} />
                <ErrorText value={row.errorMessage} />
                <small>{status[row.status?.toLowerCase() || '']}</small>
                <AnswerTools
                  text={row.content || ''}
                  taskId={row.taskId}
                  failed={!!row.errorMessage || row.status?.toLowerCase() === 'failed'}
                />
              </article>
            ),
          )}
          {live && (
            <article>
              <Answer text={live.text} sources={live.sources} />
              <p role="status">
                {running
                  ? stopping
                    ? '正在停止…'
                    : stages[live.stage || ''] || live.stage || '正在处理…'
                  : status[live.status]}
              </p>
              <ErrorText value={live.error} />
              {!running && (
                <AnswerTools
                  text={live.text}
                  taskId={live.taskId}
                  failed={!!live.error || live.status === 'failed'}
                />
              )}
              {interrupted && (
                <button onClick={() => run(live)}>
                  {live.status === 'replaced'
                    ? '接管订阅'
                    : live.taskId
                      ? '恢复回答'
                      : '重试原请求'}
                </button>
              )}
            </article>
          )}
          <ErrorText value={error} />
        </div>
      </div>
      {!history.error && !history.isLoading && !(interrupted && live.taskId) && content}
    </div>
  )
}
