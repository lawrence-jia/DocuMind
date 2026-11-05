import * as React from "react";
import { useNavigate, useParams } from "react-router-dom";

import { ChatInput } from "@/components/chat/ChatInput";
import { MessageList } from "@/components/chat/MessageList";
import { SourcesPanel } from "@/components/chat/SourcesPanel";
import { MainLayout } from "@/components/layout/MainLayout";
import { useChatStore } from "@/stores/chatStore";

export function ChatPage() {
  const navigate = useNavigate();
  const { sessionId } = useParams<{ sessionId: string }>();
  const {
    messages,
    isLoading,
    isStreaming,
    currentSessionId,
    sessionNavigation,
    clearSessionNavigation,
    isCreatingNew,
    fetchSessions,
    selectSession,
    refreshCurrentSession,
    createSession,
    disposeChat,
    knowledgeBases,
    selectedKnowledgeBaseId,
    knowledgeBasesLoading,
    knowledgeBasesError,
    fetchKnowledgeBases,
    selectKnowledgeBase
  } = useChatStore();
  const showWelcome = messages.length === 0 && !isLoading;
  const [sessionsReady, setSessionsReady] = React.useState(false);
  const [sourceSelection, setSourceSelection] = React.useState<{ messageId: string; index?: number; key: number } | null>(null);
  const sourceOpener = React.useRef<HTMLElement | null>(null);
  const openSources = React.useCallback((messageId: string, index?: number) => {
    setSourceSelection((current) => {
      if (!current && document.activeElement instanceof HTMLElement) sourceOpener.current = document.activeElement;
      return { messageId, index, key: (current?.key ?? 0) + 1 };
    });
  }, []);
  const closeSources = React.useCallback(() => {
    setSourceSelection(null);
    window.requestAnimationFrame(() => {
      if (sourceOpener.current?.isConnected) sourceOpener.current.focus();
    });
  }, []);
  const selectedSources = sourceSelection
    ? messages.find((message) => message.id === sourceSelection.messageId)?.sources ?? []
    : [];
  React.useEffect(() => setSourceSelection(null), [currentSessionId]);
  React.useEffect(() => {
    void fetchKnowledgeBases();
    return () => disposeChat();
  }, [fetchKnowledgeBases, disposeChat]);

  React.useEffect(() => {
    let active = true;
    fetchSessions()
      .catch(() => null)
      .finally(() => {
        if (active) {
          setSessionsReady(true);
        }
      });
    return () => {
      active = false;
    };
  }, [fetchSessions]);

  React.useEffect(() => {
    if (sessionId) {
      selectSession(sessionId).catch(() => null);
      return;
    }
    if (!sessionsReady || sessionNavigation) {
      return;
    }
    if (isCreatingNew) {
      return;
    }
    createSession().catch(() => null);
  }, [
    sessionId,
    sessionsReady,
    sessionNavigation,
    isCreatingNew,
    currentSessionId,
    selectSession,
    createSession,
    navigate
  ]);

  React.useEffect(() => {
    if (!sessionNavigation) return;
    if (!sessionId) {
      navigate(`/chat/${sessionNavigation}`, { replace: true });
    } else {
      clearSessionNavigation();
    }
  }, [sessionNavigation, sessionId, clearSessionNavigation, navigate]);

  return (
    <MainLayout>
      <div className="flex h-full bg-background">
        <div className="flex min-w-0 flex-1 flex-col">
        <div className="mx-auto flex w-full max-w-[800px] items-center gap-2 px-5 pt-3 text-sm sm:px-8">
          <label htmlFor="chat-knowledge-base" className="shrink-0 text-muted-foreground">知识库</label>
          <select
            id="chat-knowledge-base"
            value={selectedKnowledgeBaseId == null ? "" : String(selectedKnowledgeBaseId)}
            onChange={(event) => selectKnowledgeBase(event.target.value)}
            disabled={knowledgeBasesLoading || isStreaming}
            className="min-w-0 rounded-md border border-border bg-background px-2 py-1 text-sm"
          >
            <option value="">{knowledgeBasesLoading ? "加载中…" : "自动路由（按意图匹配）"}</option>
            {knowledgeBases.map((kb) => <option key={String(kb.id)} value={String(kb.id)}>{kb.name}</option>)}
          </select>
          {knowledgeBasesError ? <button type="button" onClick={() => void fetchKnowledgeBases()} className="text-xs text-rose-600" title={knowledgeBasesError}>加载失败，重试</button> : null}
          {!isStreaming && messages.some((message) => message.status === "streaming") ? (
            <button type="button" onClick={() => void refreshCurrentSession()} disabled={isLoading} className="shrink-0 text-xs text-muted-foreground" aria-label="刷新消息状态">刷新后台状态</button>
          ) : null}
        </div>
        <div className="flex-1 min-h-0">
          <MessageList
            messages={messages}
            isLoading={isLoading}
            isStreaming={isStreaming}
            sessionKey={currentSessionId}
            onOpenSources={openSources}
          />
        </div>
        {showWelcome ? null : (
          <div className="relative z-20 bg-background">
            <div className="mx-auto max-w-[800px] px-4 pt-2 pb-4 sm:px-6">
              <ChatInput />
            </div>
          </div>
        )}
        </div>
        {sourceSelection && selectedSources.length ? (
          <SourcesPanel
            key={sourceSelection.messageId}
            sources={selectedSources}
            selectedIndex={sourceSelection.index}
            selectionKey={sourceSelection.key}
            onClose={closeSources}
          />
        ) : null}
      </div>
    </MainLayout>
  );
}
