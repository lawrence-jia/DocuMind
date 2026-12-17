import './admin.css'
import { lazy, Suspense } from 'react'
import Workspace from '../../app/Workspace'
import Account from '../account/Account'
import Navigation from './Navigation'
import Knowledge from '../knowledge/Knowledge'
import Feedback from './Feedback'
import Mappings from './Mappings'
import System from './System'
import Audit from './Audit'
import { Routes, Route, Navigate } from 'react-router-dom'
import type { User } from '../../api/types'
import Dashboard from './Dashboard'
import Users from './Users'
import { Traces, TraceDetail } from './Traces'

const Sources = lazy(() => import('./Sources'))
const Documents = lazy(() => import('../documents/Documents'))
const Detail = lazy(() => import('../documents/Detail'))

export default function Admin({ user }: { user: User }) {
  const size = user.preferences?.pageSize || 10
  return (
    <Workspace user={user} title="管理中心" sidebar={<Navigation />}>
      <Suspense
        fallback={
          <p className="empty" role="status">
            读取中…
          </p>
        }
      >
        <Routes>
          <Route path="/admin" element={<Dashboard />} />
          <Route path="/admin/users" element={<Users user={user} size={size} />} />
          <Route path="/admin/traces" element={<Traces size={size} />} />
          <Route path="/admin/traces/:traceId" element={<TraceDetail />} />
          <Route path="/admin/audit" element={<Audit size={size} />} />
          <Route path="/admin/system" element={<System />} />
          <Route path="/admin/mappings" element={<Mappings size={size} />} />
          <Route path="/admin/feedback" element={<Feedback size={size} />} />
          <Route path="/admin/account" element={<Account user={user} />} />
          <Route path="/knowledge" element={<Knowledge size={size} />} />
          <Route path="/knowledge/:kb" element={<Documents size={size} />} />
          <Route path="/knowledge/:kb/sources" element={<Sources />} />
          <Route path="/knowledge/:kb/documents/:doc" element={<Detail />} />
          <Route path="*" element={<Navigate to="/admin" replace />} />
        </Routes>
      </Suspense>
    </Workspace>
  )
}
