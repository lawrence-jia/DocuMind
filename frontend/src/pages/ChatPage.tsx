import { DropdownMenu, DropdownMenuCheckboxItem, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger } from "@/components/ui/dropdown-menu";
import * as React from "react";
import { useNavigate, useParams } from "react-router-dom";

import { ChatInput } from "@/components/chat/ChatInput";
import { MessageList } from "@/components/chat/MessageList";
import { SourcesPanel } from "@/components/chat/SourcesPanel";
import { MainLayout } from "@/components/layout/MainLayout";
import { cn } from "@/lib/utils";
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
    selectedKnowledgeBaseIds,
    directChat,
    knowledgeBasesLoading,
    knowledgeBasesError,
    fetchKnowledgeBases,
    toggleKnowledgeBase,
    clearKnowledgeBases,
    enableDirectChat
  } = useChatStore();
  const showWelcome = messages.length === 0 && !isLoading;
  const selectedNames = knowledgeBases
    .filter((kb) => selectedKnowledgeBaseIds.includes(String(kb.id)))
    .map((kb) => kb.name);
  const scopeLabel = directChat ? "直接对话" : selectedKnowledgeBaseIds.length
    ? selectedNames.join("、") || "所选知识库不可用"
    : "选择知识库";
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
    void fetchSessions();
    return () => disposeChat();
  }, [fetchKnowledgeBases, fetchSessions, disposeChat]);

  React.useEffect(() => {
    if (sessionId) {
      selectSession(sessionId).catch(() => null);
      return;
    }
    if (sessionNavigation || isCreatingNew) return;
    createSession().catch(() => null);
  }, [
    sessionId,
    sessionNavigation,
    isCreatingNew,
    currentSessionId,
    selectSession,
    createSession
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
          <span className="shrink-0 text-muted-foreground">知识库</span>
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <button type="button" disabled={knowledgeBasesLoading || isStreaming} aria-label="选择检索知识库"
                title={scopeLabel}
                className="min-w-0 truncate rounded-md border border-border bg-background px-3 py-1.5 text-sm disabled:opacity-50">
                {knowledgeBasesLoading ? "加载中…" : scopeLabel}
              </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="start" className="max-h-72 min-w-56 overflow-y-auto">
              <DropdownMenuItem onSelect={enableDirectChat}>直接对话</DropdownMenuItem>
              <DropdownMenuItem onSelect={clearKnowledgeBases} disabled={!directChat && !selectedKnowledgeBaseIds.length}>清除选择</DropdownMenuItem>
              <DropdownMenuSeparator />
              {knowledgeBases.map(kb => {
                const id = String(kb.id);
                const checked = selectedKnowledgeBaseIds.includes(id);
                return <DropdownMenuCheckboxItem key={id} checked={checked}
                  disabled={!checked && selectedKnowledgeBaseIds.length >= 6}
                  onSelect={event => event.preventDefault()} onCheckedChange={() => toggleKnowledgeBase(id)}>
                  {kb.name}
                </DropdownMenuCheckboxItem>;
              })}
            </DropdownMenuContent>
          </DropdownMenu>
          {knowledgeBasesError ? <button type="button" onClick={() => void fetchKnowledgeBases()} className="text-xs text-rose-600" title={knowledgeBasesError}>加载失败，重试</button> : null}
          {!isStreaming && messages.some((message) => message.status === "streaming") ? (
            <button type="button" onClick={() => void refreshCurrentSession()} disabled={isLoading} className="shrink-0 text-xs text-muted-foreground" aria-label="刷新消息状态">刷新后台状态</button>
          ) : null}
        </div>
        <div className={cn("flex min-h-0 flex-1 flex-col", showWelcome && "overflow-y-auto")}>
          <div className={showWelcome ? "mt-auto shrink-0" : "min-h-0 flex-1"}>
            <MessageList
              messages={messages}
              isLoading={isLoading}
              isStreaming={isStreaming}
              sessionKey={currentSessionId}
              onOpenSources={openSources}
            />
          </div>
          <div className={cn("relative z-20 shrink-0 bg-background", showWelcome && "mb-auto")}>
            <div className="mx-auto max-w-[800px] px-4 pt-2 pb-4 sm:px-6">
              <ChatInput />
            </div>
          </div>
        </div>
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
