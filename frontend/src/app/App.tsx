import { Suspense, lazy, useEffect, useState } from 'react'
import { Navigate, useLocation } from 'react-router-dom'
import { identify, useData } from '../api/http'
import type { User } from '../api/types'
import { State } from '../ui/Common'
import Login from '../features/auth/Login'
import { entryPath, isAdminPath } from './entry'
const Admin = lazy(() => import('../features/admin/Admin'))
const ChatWorkspace = lazy(() => import('../features/chat/ChatWorkspace'))
const key = 'documind.session'
function reset() {
  sessionStorage.removeItem(key)
  identify('')
}
export default function App() {
  const [token, set] = useState(() => {
    const stored = sessionStorage.getItem(key) || ''
    identify(stored)
    return stored
  })
  const user = useData<User>('/user/me', !!token)
  const loc = useLocation()
  useEffect(() => {
    function expire() {
      reset()
      set('')
      document.documentElement.removeAttribute('data-theme')
    }
    window.addEventListener('expired', expire)
    return () => window.removeEventListener('expired', expire)
  }, [])
  useEffect(() => {
    if (user.data) document.documentElement.dataset.theme = user.data.preferences?.theme || 'system'
  }, [user.data])
  if (!token)
    return loc.pathname === '/login' ? (
      <Login management={isAdminPath(loc.state?.to)} onLogin={set} />
    ) : (
      <Navigate to="/login" state={{ to: loc.pathname + loc.search }} replace />
    )
  if (!user.data)
    return (
      <div className="empty">
        <State q={user} />
        {user.error && (
          <button
            onClick={() => {
              reset()
              set('')
            }}
          >
            返回登录
          </button>
        )}
      </div>
    )
  if (loc.pathname === '/login' || loc.pathname === '/') {
    return (
      <Navigate
        replace
        to={entryPath(user.data.role, loc.pathname === '/login' ? loc.state?.to : undefined)}
      />
    )
  }
  const Workspace = user.data.role === 'admin' ? Admin : ChatWorkspace
  return (
    <Suspense
      fallback={
        <p className="empty" role="status">
          读取中…
        </p>
      }
    >
      <Workspace key={user.data.userId} user={user.data} />
    </Suspense>
  )
}
