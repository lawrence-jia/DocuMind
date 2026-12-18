import { useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { api, date, enc, message, useData } from '../../api/http'
import type { Page, Scope, Source } from '../../api/types'
import { ErrorText, State, Pager } from '../../ui/Common'
import { Details, Identifier, PageTitle, useListParams } from './Common'
import { pct } from './Dashboard'
import { quality, RetrievalRounds, type RetrievalPath } from './RetrievalRounds'

type Candidate = {
  kbId: string
  docId: string
  chunkId: string
  channel: string
  matched: string[]
  context: string[]
}
type Replay = RetrievalPath & {
  stages: Record<string, Candidate[]>
  sent: Source[]
  positions: unknown[]
  intent?: string
  quality?: keyof typeof quality
  queries?: string[]
  followUp?: string[]
}
type FeedbackPage = {
  likes: number
  dislikes: number
  approvalRate: number | null
  page: Page<{ id: string; messageId: string; vote: number; votedAt: string }>
}
function ReplayForm({ kbId }: { kbId: string }) {
  const kb = useData<Scope[]>('/rag/knowledge-bases')
  const [result, set] = useState<Replay>(),
    [error, fail] = useState(''),
    [busy, wait] = useState(false)
  async function run(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const form = new FormData(e.currentTarget),
      question = String(form.get('question')).trim()
    if (!question) return fail('请输入回放问题')
    wait(true)
    fail('')
    set(undefined)
    try {
      set(
        await api<Replay>('/rag/retrieval-feedback/' + enc(String(form.get('kb'))) + '/replay', 'POST', {
          question,
        }),
      )
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <section>
      <h2>检索回放</h2>
      <p>
        按当前配置重跑单轮检索，可能调用模型规划和补查。查看历史任务的实际执行步骤，请在
        <Link to="/admin/traces">链路管理</Link>按任务 ID 查询。
      </p>
      <State q={kb} />
      {kb.data &&
        (!kb.data.length ? (
          <p>
            还没有可检索的知识库。<Link to="/knowledge">前往知识库</Link>
          </p>
        ) : (
          <form
            onSubmit={run}
            onChange={() => {
              set(undefined)
              fail('')
            }}
          >
            <p>按当前配置检查各阶段的候选片段和最终引用，不生成回答。</p>
            <div className="row filters">
              <select
                defaultValue={kb.data.some((k) => k.id === kbId) ? kbId : ''}
                name="kb"
                aria-label="回放知识库"
                required
                disabled={busy}
              >
                <option value="">选择知识库</option>
                {kb.data.map((k) => (
                  <option key={k.id} value={k.id}>
                    {k.name}
                  </option>
                ))}
              </select>
              <input
                aria-label="回放问题"
                placeholder="输入要排查的问题"
                name="question"
                required
                maxLength={4000}
                disabled={busy}
              />
              <button className="primary" disabled={busy}>
                {busy ? '检索中…' : '开始回放'}
              </button>
            </div>
          </form>
        ))}
      <ErrorText value={error} />
      {result && (
        <>
          <p>
            {result.intent && result.intent !== 'KB_SEARCH'
              ? '本轮跳过知识库检索'
              : result.quality && quality[result.quality]}
            {result.quality && ' · '}最终引用 {result.sent.length} 条
          </p>
          {!!result.queries?.length && <p>检索词 · {result.queries.join('、')}</p>}
          {!!result.followUp?.length && <p>补查词 · {result.followUp.join('、')}</p>}
          <RetrievalRounds {...result} />
          {result.sent.map((s) => (
            <details key={s.index}>
              <summary>{s.docName || s.docId}</summary>
              <p>{s.snippet}</p>
            </details>
          ))}
          {Object.entries(result.stages).map(([name, items]) => (
            <details key={name}>
              <summary>
                {name} · {items.length} 个候选
              </summary>
              {items.map((x, i) => (
                <div className="item" key={i}>
                  <Link to={'/knowledge/' + enc(x.kbId) + '/documents/' + enc(x.docId)}>
                    {x.channel || '查看文档'}
                  </Link>
                  <Identifier value={x.chunkId} />
                  <p>{x.matched?.join('、')}</p>
                  <pre>{x.context?.join('\n')}</pre>
                </div>
              ))}
            </details>
          ))}
          {!!result.positions.length && (
            <details>
              <summary>命中位置</summary>
              <Details value={result.positions} />
            </details>
          )}
        </>
      )}
    </section>
  )
}
export default function Feedback({ size }: { size: number }) {
  const { change, query, p } = useListParams(size)
  const q = useData<FeedbackPage>('/admin/dashboard/feedback?' + query([])),
    f = q.data
  return (
    <main className="page admin">
      <PageTitle title="问答反馈" note="查看已有评价，回放知识库检索过程。" refresh={q.refetch} />
      <ReplayForm key={p.get('kb')} kbId={p.get('kb') || ''} />
      <h2>评价记录</h2>
      <State q={q} />
      {f && !q.error && (
        <>
          <p>
            赞同 {f.likes} · 不赞同 {f.dislikes} · 赞同率 {pct(f.approvalRate)}
          </p>
          <div className="gridtable votes">
            <div className="tablehead">
              <span>消息 ID</span>
              <span>评价</span>
              <span>时间</span>
            </div>
            {f.page.records.map((x) => (
              <div className="record" key={x.id}>
                <Identifier value={x.messageId} />
                <span>{x.vote > 0 ? '赞同' : '不赞同'}</span>
                <small>{date(x.votedAt)}</small>
              </div>
            ))}
            {!f.page.records.length && <p className="empty">暂无评价记录。</p>}
          </div>
          <Pager page={f.page.current} total={f.page.total} size={size} set={change} />
        </>
      )}
    </main>
  )
}
