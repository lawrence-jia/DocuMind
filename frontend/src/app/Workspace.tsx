import { useEffect, useState, useRef, type ReactNode } from 'react'
import { NavLink, useLocation, useNavigate } from 'react-router-dom'
import { LogOut, Menu, PanelLeftClose } from 'lucide-react'
import { api } from '../api/http'
import type { User } from '../api/types'
import { Brand } from '../ui/Common'

interface Props {
  user: User
  title: string
  sidebar: ReactNode
  children: ReactNode
}

export default function Workspace({ user, title, sidebar, children }: Props) {
  const admin = user.role === 'admin'
  const loc = useLocation()
  const [open, show] = useState(false),
    [focus, set] = useState(false)
  const nav = useNavigate(),
    menu = useRef<HTMLElement>(null)
  useEffect(() => {
    document.title = admin ? 'DocuMind · 管理中心' : 'DocuMind · 问答工作区'
    return () => {
      document.title = 'DocuMind'
    }
  }, [admin])
  useEffect(() => {
    show(false)
  }, [loc.key])
  useEffect(() => {
    const size = matchMedia('(max-width:800px)')
    const resize = () => show(false)
    size.addEventListener('change', resize)
    return () => size.removeEventListener('change', resize)
  }, [])
  useEffect(() => {
    if (!open) return
    menu.current?.querySelector('button')?.focus()
    const handle = (e: KeyboardEvent) => {
      if (e.key === 'Escape') show(false)
    }
    window.addEventListener('keydown', handle)
    return () => window.removeEventListener('keydown', handle)
  }, [open])
  return (
    <div className={'workspace' + (open ? ' opened' : '') + (focus ? ' focus' : '')}>
      {open && <button className="veil" aria-label="收起侧栏" onClick={() => show(false)} />}
      <aside ref={menu}>
        <div className="row split">
          <Brand />
          <button
            className="icon"
            aria-label="收起导航"
            onClick={() => {
              set(true)
              show(false)
            }}
          >
            <PanelLeftClose />
          </button>
        </div>
        {sidebar}
        <div className="profile row">
          <NavLink to={admin ? '/admin/account' : '/account'}>
            <b>{user.username.slice(0, 1).toUpperCase()}</b>
            <span>
              {user.username}
              <small>{admin ? '管理员' : '普通用户'}</small>
            </span>
          </NavLink>
          <button
            aria-label="退出登录"
            title="退出登录"
            className="icon"
            onClick={async () => {
              try {
                await api('/auth/logout', 'POST')
              } catch {
                alert('已清除本地登录信息，服务端退出未确认。')
              } finally {
                window.dispatchEvent(new Event('expired'))
                nav('/login', { replace: true })
              }
            }}
          >
            <LogOut />
          </button>
        </div>
      </aside>
      <div className="desk" inert={open}>
        <header className="row">
          <button
            className="icon menu"
            aria-label="展开导航"
            onClick={() => {
              set(false)
              show(matchMedia('(max-width:800px)').matches)
            }}
          >
            <Menu />
          </button>
          <span>{title}</span>
        </header>
        {children}
      </div>
    </div>
  )
}
