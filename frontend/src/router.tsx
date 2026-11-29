import { UnavailablePage } from "@/pages/admin/UnavailablePage";
import { Link, Navigate, createBrowserRouter, useLocation } from "react-router-dom";
import { safeLoginDestination } from "@/utils/authRedirect";
import { Loading } from "@/components/common/Loading";

import { LoginPage } from "@/pages/LoginPage";
import { ChatPage } from "@/pages/ChatPage";
import { ChangeLogsPage } from "@/pages/ChangeLogsPage";
import { NotFoundPage } from "@/pages/NotFoundPage";
import { AdminLayout } from "@/pages/admin/AdminLayout";
import { DashboardPage } from "@/pages/admin/dashboard/DashboardPage";
import { KnowledgeListPage } from "@/pages/admin/knowledge/KnowledgeListPage";
import { KnowledgeDocumentsPage } from "@/pages/admin/knowledge/KnowledgeDocumentsPage";
import { KnowledgeChunksPage } from "@/pages/admin/knowledge/KnowledgeChunksPage";
import { KnowledgeGraphPage } from "@/pages/admin/knowledge-graph/KnowledgeGraphPage";
import { BizChangeLogPage } from "@/pages/admin/change-logs/BizChangeLogPage";
import { IntentTreePage } from "@/pages/admin/intent-tree/IntentTreePage";
import { IntentListPage } from "@/pages/admin/intent-tree/IntentListPage";
import { IntentEditPage } from "@/pages/admin/intent-tree/IntentEditPage";
import { SystemSettingsPage } from "@/pages/admin/settings/SystemSettingsPage";
import { SampleQuestionPage } from "@/pages/admin/sample-questions/SampleQuestionPage";
import { QueryTermMappingPage } from "@/pages/admin/query-term-mapping/QueryTermMappingPage";
import { UserListPage } from "@/pages/admin/users/UserListPage";
import { useAuthStore } from "@/stores/authStore";

function useAuthGate() {
  const { initialized, checking, authError, checkAuth, clearSession } = useAuthStore();
  if (!initialized || checking) return <main className="flex min-h-dvh items-center justify-center"><Loading label="正在验证登录状态" /></main>;
  if (authError) return <main className="flex min-h-dvh flex-col items-center justify-center gap-4 p-6 text-center">
    <h1 className="text-xl font-semibold">暂时无法验证登录状态</h1><p className="text-sm text-muted-foreground">{authError}</p>
    <button type="button" className="rounded-md border px-4 py-2" onClick={() => void checkAuth()}>重试</button>
    <button type="button" className="text-sm underline" onClick={clearSession}>使用其他账号登录</button>
  </main>;
  return null;
}

function RequireAuth({ children }: { children: JSX.Element }) {
  const gate = useAuthGate();
  const location = useLocation();
  const isAuthenticated = useAuthStore(state => state.isAuthenticated);
  if (gate) return gate;
  if (!isAuthenticated) return <Navigate to="/login" replace state={{ from: location.pathname + location.search + location.hash }} />;
  return children;
}

function RequireAdmin({ children }: { children: JSX.Element }) {
  const gate = useAuthGate();
  const location = useLocation();
  const { user, isAuthenticated } = useAuthStore();
  if (gate) return gate;
  if (!isAuthenticated) return <Navigate to="/login" replace state={{ from: location.pathname + location.search + location.hash }} />;
  if (user?.role !== "admin") return <main className="flex min-h-dvh flex-col items-center justify-center gap-4 p-6 text-center">
    <h1 className="text-xl font-semibold">没有管理后台访问权限</h1><p className="text-sm text-muted-foreground">当前账号仍已登录，管理员可以为你调整角色。</p>
    <Link className="rounded-md border px-4 py-2" to="/chat">返回知识对话</Link>
  </main>;
  return children;
}

function RedirectIfAuth({ children }: { children: JSX.Element }) {
  const gate = useAuthGate();
  const location = useLocation();
  const isAuthenticated = useAuthStore(state => state.isAuthenticated);
  if (gate) return gate;
  if (isAuthenticated) return <Navigate to={safeLoginDestination((location.state as { from?: unknown } | null)?.from)} replace />;
  return children;
}

function HomeRedirect() {
  const gate = useAuthGate();
  const isAuthenticated = useAuthStore(state => state.isAuthenticated);
  if (gate) return gate;
  return <Navigate to={isAuthenticated ? "/chat" : "/login"} replace />;
}

export const router = createBrowserRouter([
  {
    path: "/",
    element: <HomeRedirect />
  },
  {
    path: "/login",
    element: (
      <RedirectIfAuth>
        <LoginPage />
      </RedirectIfAuth>
    )
  },
  {
    path: "/chat",
    element: (
      <RequireAuth>
        <ChatPage />
      </RequireAuth>
    )
  },
  {
    path: "/chat/:sessionId",
    element: (
      <RequireAuth>
        <ChatPage />
      </RequireAuth>
    )
  },
  {
    path: "/change-logs",
    element: (
      <RequireAuth>
        <ChangeLogsPage />
      </RequireAuth>
    )
  },
  {
    path: "/admin",
    element: (
      <RequireAdmin>
        <AdminLayout />
      </RequireAdmin>
    ),
    children: [
      {
        index: true,
        element: <Navigate to="/admin/dashboard" replace />
      },
      {
        path: "dashboard",
        element: <DashboardPage />
      },
      {
        path: "knowledge",
        element: <KnowledgeListPage />
      },
      {
        path: "knowledge/:kbId",
        element: <KnowledgeDocumentsPage />
      },
      {
        path: "knowledge/:kbId/docs/:docId",
        element: <KnowledgeChunksPage />
      },
      {
        path: "knowledge-graph",
        element: <KnowledgeGraphPage />
      },
      {
        path: "intent-tree",
        element: <IntentTreePage />
      },
      {
        path: "intent-list",
        element: <IntentListPage />
      },
      {
        path: "intent-list/:id/edit",
        element: <IntentEditPage />
      },
      {
        path: "ingestion",
        element: <UnavailablePage name="数据通道" />
      },
      {
        path: "traces",
        element: <UnavailablePage name="链路追踪" />
      },
      {
        path: "traces/:traceId",
        element: <UnavailablePage name="链路追踪" />
      },
      {
        path: "change-logs",
        element: <BizChangeLogPage />
      },
      {
        path: "settings",
        element: <SystemSettingsPage />
      },
      {
        path: "sample-questions",
        element: <SampleQuestionPage />
      },
      {
        path: "mappings",
        element: <QueryTermMappingPage />
      },
      {
        path: "users",
        element: <UserListPage />
      }
    ]
  },
  {
    path: "*",
    element: <NotFoundPage />
  }
]);
