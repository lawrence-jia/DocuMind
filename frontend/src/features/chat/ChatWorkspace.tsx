import './chat.css'
import { useRef, useState } from 'react'
import { useInfiniteQuery } from '@tanstack/react-query'
import { Link, NavLink, Route, Routes, Navigate, useLocation, useNavigate } from 'react-router-dom'
import { Search, SquarePen, Ellipsis, MessageSquareText } from 'lucide-react'
import { api, enc, refresh, message } from '../../api/http'
import type { Conversation, User, Drafts } from '../../api/types'
import { State, Dialog, ErrorText } from '../../ui/Common'
import Workspace from '../../app/Workspace'
import Account from '../account/Account'
import Chat from './Chat'

export default function ChatWorkspace({ user }: { user: User }) {
  const loc = useLocation(),
    nav = useNavigate()
  const drafts = useRef<Drafts>(new Map())
  const [search, find] = useState('')
  const [item, select] = useState<Conversation>(),
    [busy, wait] = useState(false),
    [error, fail] = useState('')
  const q = useInfiniteQuery({
    queryKey: ['/conversations?history'],
    initialPageParam: 1,
    queryFn: ({ pageParam, signal }) =>
      api<Conversation[]>('/conversations?page=' + pageParam + '&size=30', 'GET', undefined, signal),
    getNextPageParam: (page, pages) => (page.length === 30 ? pages.length + 1 : undefined),
  })
  const conversations = q.data?.pages.flat()
  const matches = conversations?.filter((c) =>
    (c.title || '未命名对话').toLowerCase().includes(search.trim().toLowerCase()),
  )
  async function change(title?: string) {
    if (!item || busy) return
    wait(true)
    fail('')
    try {
      const id = item.conversationId
      if (title === undefined) {
        await api('/conversations/' + enc(id), 'DELETE')
        drafts.current.delete(id)
        if (loc.pathname === '/chat/' + id) nav('/chat', { replace: true })
      } else {
        if (!title || Array.from(title).length > 128) return fail('对话标题须为 1 至 128 个字符')
        await api('/conversations/' + enc(id), 'PUT', { title })
      }
      select(undefined)
      await refresh('/conversations?')
    } catch (e) {
      fail(message(e))
    } finally {
      wait(false)
    }
  }
  const title = conversations?.find((x) => loc.pathname === '/chat/' + x.conversationId)?.title
  const sidebar = (
    <>
      <Link className="new" to="/chat" onClick={() => find('')}>
        <SquarePen />
        新建对话
      </Link>
      <label className="input history-search">
        <Search />
        <input
          aria-label="筛选已加载的对话"
          type="search"
          value={search}
          onChange={(e) => find(e.target.value)}
          placeholder="搜索最近对话"
        />
      </label>
      <h3>最近对话</h3>
      <div className="history">
        <State q={q} />
        {matches?.map((c) => (
          <div key={c.conversationId} className="conversation">
            <NavLink title={c.title} to={'/chat/' + enc(c.conversationId)}>
              <MessageSquareText />
              <span>{c.title || '未命名对话'}</span>
            </NavLink>
            <button
              className="icon"
              aria-label={'管理 ' + c.title}
              onClick={() => {
                fail('')
                select(c)
              }}
            >
              <Ellipsis />
            </button>
          </div>
        ))}
        {conversations && !conversations.length && <small>对话将在这里保留</small>}
        {search && matches?.length === 0 && <small>已加载的对话中没有匹配结果</small>}
        {q.hasNextPage && (
          <button disabled={q.isFetchingNextPage} onClick={() => q.fetchNextPage()}>
            加载更多
          </button>
        )}
      </div>
    </>
  )
  return (
    <Workspace
      user={user}
      sidebar={sidebar}
      title={loc.pathname === '/account' ? '账户设置' : title || '新对话'}
    >
      <Routes>
        <Route path="/chat/:id?" element={<Chat drafts={drafts.current} />} />
        <Route path="/account" element={<Account user={user} />} />
        <Route path="*" element={<Navigate replace to="/chat" />} />
      </Routes>
      {item && (
        <Dialog title="管理对话" close={() => !busy && select(undefined)}>
          <form
            onSubmit={(e) => {
              e.preventDefault()
              change(String(new FormData(e.currentTarget).get('title') ?? '').trim())
            }}
          >
            <label>
              对话标题
              <input name="title" defaultValue={item.title} required />
            </label>
            <ErrorText value={error} />
            <div className="row split">
              <button
                type="button"
                className="danger"
                disabled={busy}
                onClick={() => {
                  if (confirm('永久删除对话「' + item.title + '」及所有消息？')) change()
                }}
              >
                删除对话
              </button>
              <button disabled={busy} className="primary">
                保存标题
              </button>
            </div>
          </form>
        </Dialog>
      )}
    </Workspace>
  )
}
