import { useState, type FormEvent } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { Plus, BookMarked, Search, RefreshCw } from 'lucide-react'
import { api, date, enc, message, refresh, useData } from '../../api/http'
import type { Page, Library } from '../../api/types'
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
export default function Knowledge({ size }: { size: number }) {
  const { page, keyword, change } = useFilters()
  const q = useData<Page<Library>>(base + '?current=' + page + '&size=' + size + '&name=' + enc(keyword))
  const [editing, set] = useState<Library | null>(),
    [busy, wait] = useState(false),
    [error, fail] = useState('')
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if (busy) return
    const f = new FormData(e.currentTarget)
    wait(true)
    fail('')
    try {
      if (!f.has('vector') && !f.has('keyword')) throw Error('请至少开启一种检索方式')
      await api(base + (editing ? '/' + enc(editing.id) : ''), editing ? 'PUT' : 'POST', {
        name: String(f.get('name')).trim(),
        collectionName: f.get('collection') || undefined,
        keywordEnabled: f.has('keyword') === editing?.keywordEnabled ? undefined : f.has('keyword'),
        vectorEnabled: f.has('vector') === editing?.vectorEnabled ? undefined : f.has('vector'),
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
        <button
          className="primary"
          onClick={() => {
            fail('')
            set(null)
          }}
        >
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
                    k.fallbackPolicy === 'GENERAL_FALLBACK' ? '允许通用知识补充' : '仅依据知识库',
                  ]
                    .filter(Boolean)
                    .join(' · ')}
                </p>
                <div className="row">
                  <Link to={'/knowledge/' + enc(k.id)}>管理文档</Link>
                  <button
                    onClick={() => {
                      fail('')
                      set(k)
                    }}
                  >
                    编辑
                  </button>
                  <Action
                    danger
                    title="删除"
                    confirm={
                      '删除知识库「' +
                      k.name +
                      '」及其中的 ' +
                      k.documentCount +
                      ' 份文档？此操作无法撤销。'
                    }
                    run={async () => {
                      await api(base + '/' + enc(k.id), 'DELETE')
                      await reload()
                    }}
                  />
                </div>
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
              <input type="checkbox" name="vector" defaultChecked={editing?.vectorEnabled ?? true} />
              向量检索
            </label>
            <label>
              未找到依据时
              <select name="fallbackPolicy" defaultValue={editing?.fallbackPolicy ?? 'STRICT_ABSTAIN'}>
                <option value="STRICT_ABSTAIN">仅说明未找到依据（默认）</option>
                <option value="GENERAL_FALLBACK">允许单独生成通用知识回答</option>
              </select>
              <small>通用回答会单独标明，不带知识库引用。选择多个库时，所有库都允许才生效。</small>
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
