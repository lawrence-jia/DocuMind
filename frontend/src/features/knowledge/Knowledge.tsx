import { useState, type FormEvent } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { Plus, BookMarked, Search, RefreshCw } from 'lucide-react'
import { api, date, enc, message, refresh, useData } from '../../api/http'
import type { Page, Library, RagSettings } from '../../api/types'
import { Dialog, ErrorText, Action, State, Pager } from '../../ui/Common'
export const base = '/knowledge-base'
export async function reload() {
  await Promise.all([
    refresh(base),
    refresh('/rag/knowledge-bases'),
    refresh('/admin/dashboard/'),
    refresh('/biz-change-logs'),
  ])
}
export function useFilters() {
  const [params, set] = useSearchParams(),
    page = Math.max(1, Number(params.get('page')) || 1),
    keyword = params.get('keyword') || ''
  const change = (page: number, keywordValue = keyword) =>
    set({ page: String(page), keyword: keywordValue })
  return { page, keyword, change }
}
export function SearchBox({
  keyword,
  change,
  hint,
}: {
  keyword: string
  change: (p: number, k: string) => void
  hint: string
}) {
  return (
    <form
      className="input search"
      onSubmit={(e) => {
        e.preventDefault()
        change(1, String(new FormData(e.currentTarget).get('q')).trim())
      }}
    >
      <Search />
      <input
        aria-label={hint}
        type="search"
        name="q"
        key={keyword}
        defaultValue={keyword}
        placeholder={hint}
      />
      <button>搜索</button>
    </form>
  )
}
const names: Record<string, string> = { ready: '可用', initializing: '初始化中', failed: '初始化失败' }
function EmbeddingModel() {
  const settings = useData<RagSettings>('/rag/settings')
  if (!settings.data) return <State q={settings} />
  const { ai, rag } = settings.data
  const candidates = ai.embedding.candidates.filter(
    (m) => m.enabled && m.id && m.model && m.serviceOrigin && m.dimension === rag.default.dimension,
  )
  if (!candidates.length)
    return <p role="alert">没有已启用且维度匹配的向量模型。请检查系统配置，或仅使用关键词检索。</p>
  const preferred = ai.embedding.defaultModel?.toLowerCase()
  const selected =
    candidates.find((m) => m.id.toLowerCase() === preferred) ??
    candidates.find((m) => m.model.toLowerCase() === preferred)
  return (
    <label>
      向量模型
      <select name="embeddingModel" required defaultValue={selected?.id ?? ''}>
        <option value="" disabled>
          请选择向量模型
        </option>
        {candidates.map((m) => (
          <option key={m.id} value={m.id}>
            {m.model} · {m.id}
          </option>
        ))}
      </select>
    </label>
  )
}
export default function Knowledge({ size }: { size: number }) {
  const { page, keyword, change } = useFilters()
  const q = useData<Page<Library>>(base + '?current=' + page + '&size=' + size + '&name=' + enc(keyword))
  const [editing, set] = useState<Library | null>(),
    [vector, setVector] = useState(true),
    [busy, wait] = useState(false),
    [error, fail] = useState('')
  function open(library: Library | null) {
    fail('')
    setVector(library?.vectorEnabled ?? true)
    set(library)
  }
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const f = new FormData(e.currentTarget)
    const name = String(f.get('name')).trim().replace(/\s+/g, ' ')
    if (!name || Array.from(name).length > 128) return fail('知识库名称须为 1 至 128 个字符')
    if (!vector && !f.has('keyword')) return fail('请至少开启一种检索方式')
    const embeddingModel = f.get('embeddingModel') || undefined
    if (vector && !editing?.embeddingModel && !embeddingModel) return fail('请选择向量模型')
    wait(true)
    fail('')
    try {
      await api(base + (editing ? '/' + enc(editing.id) : ''), editing ? 'PUT' : 'POST', {
        name,
        embeddingModel,
        collectionName: f.get('collection') || undefined,
        keywordEnabled: f.has('keyword') === editing?.keywordEnabled ? undefined : f.has('keyword'),
        vectorEnabled: vector === editing?.vectorEnabled ? undefined : vector,
        fallbackPolicy: f.get('fallbackPolicy'),
      })
      if (!editing) change(1, '')
      set(undefined)
      await reload()
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <main className="page">
      <div className="row split">
        <h1>知识库</h1>
        <button className="primary" onClick={() => open(null)}>
          <Plus />
          新建知识库
        </button>
      </div>
      <div className="row split toolbar">
        <SearchBox keyword={keyword} change={change} hint="按名称查找知识库" />
        <button className="icon" aria-label="刷新" onClick={reload}>
          <RefreshCw />
        </button>
      </div>
      <State q={q} />
      {q.data && (
        <>
          <div className="libraries">
            {q.data.records.map((k) => (
              <section key={k.id}>
                <div className="row split">
                  <BookMarked />
                  <small>{names[k.initStatus] || k.initStatus}</small>
                </div>
                <h2>
                  <Link to={'/knowledge/' + enc(k.id)}>{k.name}</Link>
                </h2>
                <small>
                  {k.documentCount} 份文档 · {date(k.updateTime)}
                </small>
                <ErrorText value={k.initError} />
                <p>
                  {[
                    k.keywordEnabled && '关键词检索',
                    k.vectorEnabled && '向量检索',
                    k.fallbackPolicy === 'GENERAL_FALLBACK' ? '无依据时允许通用回答' : '仅依据知识库',
                  ]
                    .filter(Boolean)
                    .join(' · ')}
                </p>
                <div className="row">
                  <Link to={'/knowledge/' + enc(k.id)}>管理文档</Link>
                  <button disabled={k.initStatus === 'initializing'} onClick={() => open(k)}>
                    编辑
                  </button>
                  <Action
                    danger
                    title="删除"
                    disabled={k.documentCount > 0 || k.initStatus === 'initializing'}
                    confirm={'删除空知识库「' + k.name + '」？此操作无法撤销，集合标识不可复用。'}
                    run={async () => {
                      await api(base + '/' + enc(k.id), 'DELETE')
                      await reload()
                    }}
                  />
                </div>
                {k.documentCount > 0 && <small>删除知识库前须先清空文档。</small>}
              </section>
            ))}
          </div>
          {!q.data.records.length && (
            <p className="empty">
              {keyword ? '未找到匹配的知识库。' : '还没有知识库。请新建知识库并上传资料。'}
            </p>
          )}
          <Pager total={q.data.total} page={page} size={size} set={change} />
        </>
      )}
      {editing !== undefined && (
        <Dialog title={editing ? '编辑知识库' : '新建知识库'} close={() => !busy && set(undefined)}>
          <form onSubmit={save}>
            <label>
              知识库名称
              <input name="name" required defaultValue={editing?.name} />
            </label>
            {!editing && (
              <label>
                存储集合标识
                <input
                  name="collection"
                  required
                  pattern="[a-z0-9][a-z0-9_]{0,63}"
                  placeholder="小写字母、数字或下划线"
                />
                <small>首位不能是下划线，删除后不可复用。</small>
              </label>
            )}
            <label className="check">
              <input type="checkbox" name="keyword" defaultChecked={editing?.keywordEnabled ?? true} />
              关键词检索
            </label>
            <label className="check">
              <input type="checkbox" checked={vector} onChange={(e) => setVector(e.target.checked)} />
              向量检索
            </label>
            {vector && (
              editing?.embeddingModel ? (
                <small>已绑定向量模型 · {editing.embeddingModel}</small>
              ) : (
                <EmbeddingModel />
              )
            )}
            <label>
              未找到依据时
              <select name="fallbackPolicy" defaultValue={editing?.fallbackPolicy ?? 'STRICT_ABSTAIN'}>
                <option value="STRICT_ABSTAIN">仅说明未找到依据（默认）</option>
                <option value="GENERAL_FALLBACK">允许单独生成通用知识回答</option>
              </select>
              <small>仅在确认无依据、未带附件且所有选中库均允许时启用。通用回答会单独标明，不带知识库引用。</small>
            </label>
            <ErrorText value={error} />
            <button className="primary" disabled={busy}>
              {busy ? '保存中…' : '保存'}
            </button>
          </form>
        </Dialog>
      )}
    </main>
  )
}
