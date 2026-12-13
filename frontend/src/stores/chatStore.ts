import { create } from "zustand";
import { toast } from "sonner";

import type { KnowledgeBase, Message, Session, Source } from "@/types";
import {
  listMessages, listSessions, deleteSession as deleteSessionRequest,
  renameSession as renameSessionRequest, type ConversationMessageVO
} from "@/services/sessionService";
import { listKnowledgeBases, stopTask } from "@/services/chatService";
import { createStreamResponse, StreamRequestError } from "@/hooks/useStreamResponse";
import { storage } from "@/utils/storage";

interface ChatState {
  sessions: Session[];
  currentSessionId: string | null;
  sessionNavigation: string | null;
  clearSessionNavigation: () => void;
  messages: Message[];
  isLoading: boolean;
  sessionsLoaded: boolean;
  inputFocusKey: number;
  isStreaming: boolean;
  isCreatingNew: boolean;
  streamTaskId: string | null;
  streamAbort: (() => void) | null;
  streamingMessageId: string | null;
  cancelRequested: boolean;
  knowledgeBases: KnowledgeBase[];
  selectedKnowledgeBaseIds: string[];
  directChat: boolean;
  knowledgeBasesLoading: boolean;
  knowledgeBasesError: string | null;
  fetchKnowledgeBases: () => Promise<void>;
  toggleKnowledgeBase: (id: string) => void;
  clearKnowledgeBases: () => void;
  enableDirectChat: () => void;
  fetchSessions: () => Promise<void>;
  createSession: () => Promise<string>;
  deleteSession: (sessionId: string) => Promise<void>;
  renameSession: (sessionId: string, title: string) => Promise<void>;
  selectSession: (sessionId: string) => Promise<void>;
  refreshCurrentSession: () => Promise<void>;
  disposeChat: () => void;
  updateSessionTitle: (sessionId: string, title: string) => void;
  sendMessage: (content: string, attachments?: import("@/types").ChatAttachment[]) => Promise<boolean>;
  cancelGeneration: () => void;
}

let historyVersion = 0;
let sessionsVersion = 0;
let knowledgeBasesVersion = 0;
let stopTimer: ReturnType<typeof setTimeout> | undefined;
let historyPollTimer: ReturnType<typeof setTimeout> | undefined;
const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL || "/api/documind").replace(/\/$/, "");
const emptyKnowledgeScope = { selectedKnowledgeBaseIds: [] as string[], directChat: false };

export function mapHistoryMessage(item: ConversationMessageVO): Message {
  return {
    id: String(item.id),
    role: item.role === "assistant" ? "assistant" : "user",
    content: item.content || "",
    images: item.images || [], attachments: item.attachments || [],
    createdAt: item.createTime,
    status: item.status === "RUNNING" ? "streaming" : item.status === "FAILED" ? "error" : item.status === "CANCELLED" ? "cancelled" : "done",
    sources: item.sources || [],
    taskId: item.taskId,
    errorCode: item.errorCode,
    errorMessage: item.errorMessage
  };
}

export const useChatStore = create<ChatState>((set, get) => {
  const clearStream = () => {
    activeStop = null;
    clearTimeout(stopTimer);
    stopTimer = undefined;
    return { isStreaming: false, streamTaskId: null, streamAbort: null, streamingMessageId: null, cancelRequested: false };
  };
  const abortStream = () => {
    clearTimeout(historyPollTimer);
    historyPollTimer = undefined;
    const abort = get().streamAbort;
    set(clearStream());
    abort?.();
  };
  const refreshHistory = async (sessionId: string, version: number, pollsRemaining = 15) => {
    try {
      const data = await listMessages(sessionId);
      if (historyVersion === version && get().currentSessionId === sessionId && !get().isStreaming) {
        const mapped = data.map(mapHistoryMessage);
        set({ messages: mapped });
        const runningMessage = data.find(
          (message) => message.role === "assistant" && message.status === "RUNNING" && Boolean(message.taskId)
        );
        if (pollsRemaining > 0 && runningMessage?.taskId) {
          void resumeStreamingMessage(sessionId, String(runningMessage.id), runningMessage.taskId);
          return;
        }
        if (pollsRemaining > 0 && data.some((message) => message.status === "RUNNING")) {
          clearTimeout(historyPollTimer);
          historyPollTimer = setTimeout(() => {
            if (historyVersion === version && get().currentSessionId === sessionId && !get().isStreaming) {
              void refreshHistory(sessionId, version, pollsRemaining - 1);
            }
          }, 2000);
        }
      }
    } catch (error) {
      if (historyVersion === version && get().currentSessionId === sessionId) {
        toast.error((error as Error).message || "加载消息失败");
      }
    } finally {
      if (historyVersion === version && get().currentSessionId === sessionId) set({ isLoading: false });
    }
  };

  const resumeStreamingMessage = async (sessionId: string, messageId: string, taskId: string) => {
    if (get().isStreaming || get().currentSessionId !== sessionId) return;
    clearTimeout(historyPollTimer);
    historyPollTimer = undefined;
    let currentMessageId = messageId;
    const updateMessage = (update: (message: Message) => Message) => {
      set((state) => ({
        messages: state.messages.map((message) => (message.id === currentMessageId ? update(message) : message))
      }));
    };
    const finish = (status: "done" | "cancelled" | "error", errorMessage?: string) => {
      updateMessage((message) => ({ ...message, status, errorMessage }));
      set(clearStream());
    };
    const token = storage.getToken();
    const resumeUrl = `${API_BASE_URL}/rag/v3/resume?taskId=${encodeURIComponent(taskId)}`;
    const stream = createStreamResponse(
      {
        url: resumeUrl,
        method: "GET",
        headers: token ? { Authorization: token } : undefined,
        reconnect: {
          getResumeUrl: () => resumeUrl
        }
      },
      {
        onMeta: (payload) => {
          if (!isCurrent()) return;
          if (payload.messageId != null) {
            const nextId = String(payload.messageId);
            updateMessage((message) => ({ ...message, id: nextId, taskId: payload.taskId }));
            currentMessageId = nextId;
          }
          set({ streamTaskId: payload.taskId, streamingMessageId: currentMessageId });
          if (get().cancelRequested) requestStop();
        },
        onReplaced: () => { if (isCurrent()) set(clearStream()); },
        onSnapshot: (payload) => {
          if (!isCurrent() || typeof payload?.content !== "string") return;
          updateMessage((message) => ({ ...message, content: payload.content, status: "streaming" }));
        },
        onProgress: (payload) => {
          if (!isCurrent() || !["understand", "retrieve", "answer"].includes(payload?.stage)) return;
          updateMessage((message) => ({ ...message, ragStage: payload.stage }));
        },
        onMessage: (payload) => {
          if (!isCurrent() || payload?.type !== "response" || typeof payload.delta !== "string") return;
          updateMessage((message) => ({ ...message, content: message.content + payload.delta }));
        },
        onSources: (payload) => {
          if (!isCurrent() || !Array.isArray(payload?.sources)) return;
          updateMessage((message) => ({ ...message, sources: payload.sources as Source[] }));
        },
        onFinish: () => {
          if (isCurrent()) {
            finish("done");
            void get().fetchSessions();
          }
        },
        onCancel: () => {
          if (isCurrent()) {
            finish("cancelled");
            void get().fetchSessions();
          }
        },
        onError: (error) => {
          if (isCurrent()) {
            finish("error", error.message);
            toast.error(error.message);
            void get().fetchSessions();
          }
        }
      }
    );
    const isCurrent = () => get().isStreaming && get().streamAbort === stream.cancel;
    const timeoutStop = () => {
      clearTimeout(stopTimer);
      stopTimer = setTimeout(() => {
        if (!isCurrent() || !get().cancelRequested) return;
        const id = get().currentSessionId;
        finish("error", "停止响应超时，正在刷新消息");
        stream.cancel();
        toast.error("停止响应超时，正在刷新消息");
        if (id) void refreshHistory(id, ++historyVersion);
      }, 8000);
    };
    const requestStop = () => {
      const currentTaskId = get().streamTaskId;
      if (!currentTaskId || !isCurrent()) return;
      void stopTask(currentTaskId)
        .then(() => {
          if (isCurrent() && get().cancelRequested) timeoutStop();
        })
        .catch((error: Error) => {
          if (!isCurrent()) return;
          clearTimeout(stopTimer);
          set({ cancelRequested: false });
          toast.error(error.message || "停止生成失败，请重试");
        });
    };
    set({
      isStreaming: true,
      streamTaskId: taskId,
      streamingMessageId: messageId,
      streamAbort: stream.cancel,
      cancelRequested: false
    });
    activeStop = () => {
      if (!isCurrent() || get().cancelRequested) return;
      set({ cancelRequested: true });
      timeoutStop();
      if (get().streamTaskId) requestStop();
    };
    try {
      await stream.start();
    } catch (error) {
      if (!isCurrent()) return;
      const msg = (error as Error).message || "恢复生成流失败";
      finish("error", msg);
      void refreshHistory(sessionId, ++historyVersion, 0);
      toast.error(msg);
      void get().fetchSessions();
    } finally {
      if (isCurrent()) finish("error", "连接已结束，但未收到生成终态");
    }
  };
  return {
    sessions: [], currentSessionId: null, sessionNavigation: null, clearSessionNavigation: () => set({ sessionNavigation: null }), messages: [], isLoading: false, sessionsLoaded: false,
    inputFocusKey: 0, isStreaming: false, isCreatingNew: false,
    streamTaskId: null, streamAbort: null, streamingMessageId: null,
    cancelRequested: false, knowledgeBases: [], ...emptyKnowledgeScope,
    knowledgeBasesLoading: false, knowledgeBasesError: null,
    fetchKnowledgeBases: async () => {
      const version = ++knowledgeBasesVersion;
      set({ knowledgeBasesLoading: true, knowledgeBasesError: null });
      try {
        const data = await listKnowledgeBases();
        if (version === knowledgeBasesVersion) set({
          knowledgeBases: data,
          knowledgeBasesLoading: false
        });
      } catch (error) {
        if (version === knowledgeBasesVersion) set({ knowledgeBasesLoading: false, knowledgeBasesError: (error as Error).message || "加载知识库失败" });
      }
    },
    toggleKnowledgeBase: (id) => set(state => {
      const selected = state.selectedKnowledgeBaseIds;
      if (selected.includes(id)) return { selectedKnowledgeBaseIds: selected.filter(value => value !== id) };
      if (selected.length >= 6 || !state.knowledgeBases.some(kb => String(kb.id) === id)) return state;
      return { selectedKnowledgeBaseIds: [...selected, id], directChat: false };
    }),
    clearKnowledgeBases: () => set(emptyKnowledgeScope),
    enableDirectChat: () => set({ selectedKnowledgeBaseIds: [], directChat: true }),
    fetchSessions: async () => {
      const version = ++sessionsVersion;
      try {
        const data = await listSessions();
        if (version !== sessionsVersion) return;
        const sessions = data.map((item) => ({ id: item.conversationId, title: item.title || "新对话", lastTime: item.lastTime }))
          .sort((a, b) => (b.lastTime ? new Date(b.lastTime).getTime() : 0) - (a.lastTime ? new Date(a.lastTime).getTime() : 0));
        set({ sessions, sessionsLoaded: true });
      } catch (error) {
        if (version === sessionsVersion) {
          set({ sessionsLoaded: true });
          toast.error((error as Error).message || "加载会话失败");
        }
      }
    },
    createSession: async () => {
      ++historyVersion;
      abortStream();
      set({ currentSessionId: null, sessionNavigation: null, messages: [], isLoading: false, isCreatingNew: true, ...emptyKnowledgeScope });
      return "";
    },
    deleteSession: async (sessionId) => {
      try {
        await deleteSessionRequest(sessionId);
        if (get().currentSessionId === sessionId) {
          ++historyVersion;
          abortStream();
          set({ currentSessionId: null, messages: [], isLoading: false, ...emptyKnowledgeScope });
        }
        set((state) => ({ sessions: state.sessions.filter((session) => session.id !== sessionId) }));
        toast.success("删除成功");
      } catch (error) { toast.error((error as Error).message || "删除会话失败"); }
    },
    renameSession: async (sessionId, title) => {
      const nextTitle = title.trim();
      if (!nextTitle) return;
      try {
        await renameSessionRequest(sessionId, nextTitle);
        set((state) => ({ sessions: state.sessions.map((session) => session.id === sessionId ? { ...session, title: nextTitle } : session) }));
        toast.success("已重命名");
      } catch (error) { toast.error((error as Error).message || "重命名失败"); }
    },
    selectSession: async (sessionId) => {
      const switching = get().currentSessionId !== sessionId;
      if (!sessionId || (!switching && (get().messages.length > 0 || get().isLoading))) return;
      const version = ++historyVersion;
      abortStream();
      set({
        isLoading: true, currentSessionId: sessionId, sessionNavigation: null, messages: [], isCreatingNew: false,
        ...(switching ? emptyKnowledgeScope : {})
      });
      await refreshHistory(sessionId, version);
    },
    refreshCurrentSession: async () => {
      const sessionId = get().currentSessionId;
      if (!sessionId || get().isStreaming) return;
      const version = ++historyVersion;
      clearTimeout(historyPollTimer);
      set({ isLoading: true });
      await refreshHistory(sessionId, version);
    },
    disposeChat: () => {
      ++historyVersion;
      ++sessionsVersion;
      ++knowledgeBasesVersion;
      abortStream();
      set({ messages: [], currentSessionId: null, sessionNavigation: null, isLoading: false, knowledgeBases: [], knowledgeBasesLoading: false, ...emptyKnowledgeScope });
    },
    updateSessionTitle: (sessionId, title) => set((state) => ({ sessions: state.sessions.map((session) => session.id === sessionId ? { ...session, title } : session) })),
    sendMessage: async (content, attachments = []) => {
      let accepted = false;
      const trimmed = content.trim();
      const { selectedKnowledgeBaseIds, directChat, knowledgeBases, currentSessionId } = get();
      if (!trimmed || get().isStreaming || get().isLoading) return false;
      if (!directChat && !selectedKnowledgeBaseIds.length && !attachments.length) {
        toast.error("请选择知识库，或切换到直接对话");
        return false;
      }
      if (get().messages.some((message) => message.role === "assistant" && message.status === "streaming")) {
        toast.error("本会话仍有后台任务，请刷新状态或稍后再试");
        return false;
      }
      if (selectedKnowledgeBaseIds.some(id => !knowledgeBases.some(kb => String(kb.id) === id))) {
        toast.error("已选知识库不可用，请重新选择");
        return false;
      }
      clearTimeout(historyPollTimer);
      ++historyVersion;
      const requestId = crypto.randomUUID();
      const assistantId = `assistant-${requestId}`;
      const now = new Date().toISOString();
      set((state) => ({
        messages: [...state.messages, { id: `user-${requestId}`, role: "user", content: trimmed, images: attachments.filter(a => a.kind === "image"), attachments: attachments.filter(a => a.kind === "document"), status: "done", createdAt: now },
          { id: assistantId, role: "assistant", content: "", status: "streaming", createdAt: now }],
        isStreaming: true, streamingMessageId: assistantId, inputFocusKey: Date.now(), streamTaskId: null, cancelRequested: false
      }));
      let currentMessageId = assistantId;
      const updateMessage = (update: (message: Message) => Message) => {
        set((state) => ({ messages: state.messages.map((message) => message.id === currentMessageId ? update(message) : message) }));
      };
      const finish = (status: "done" | "cancelled" | "error", errorMessage?: string) => {
        updateMessage((message) => ({ ...message, status, errorMessage }));
        set(clearStream());
      };
      const failStream = (message: string) => {
        finish("error", message);
        toast.error(message);
        void get().fetchSessions();
      };
      const token = storage.getToken();
      const stream = createStreamResponse({
        url: `${API_BASE_URL}/rag/v3/chat`,
        body: { question: trimmed, ...(attachments.length ? { attachmentIds: attachments.map(a => a.id) } : {}), kbIds: selectedKnowledgeBaseIds, ...(directChat ? { directChat: true } : {}), requestId, ...(currentSessionId ? { conversationId: currentSessionId } : {}) },
        headers: token ? { Authorization: token } : undefined,
        reconnect: {
          getResumeUrl: () => get().streamTaskId ? `${API_BASE_URL}/rag/v3/resume?taskId=${encodeURIComponent(get().streamTaskId!)}` : null
        }
      }, {
        onMeta: (payload) => {
          if (!isCurrent()) return;
          accepted = true;
          if (payload.messageId != null) {
            const id = String(payload.messageId);
            updateMessage((message) => ({ ...message, id, taskId: payload.taskId }));
            currentMessageId = id;
          }
          set((state) => ({
            currentSessionId: payload.conversationId || state.currentSessionId,
            sessionNavigation: currentSessionId ? null : payload.conversationId,
            isCreatingNew: false, streamTaskId: payload.taskId, streamingMessageId: currentMessageId,
            sessions: payload.conversationId && !state.sessions.some((session) => session.id === payload.conversationId)
              ? [{ id: payload.conversationId, title: "新对话", lastTime: now }, ...state.sessions] : state.sessions
          }));
          void get().fetchSessions();
          if (get().cancelRequested) requestStop();
        },
        onReplaced: () => { if (isCurrent()) set(clearStream()); },
        onSnapshot: (payload) => {
          if (!isCurrent() || typeof payload?.content !== "string") return;
          updateMessage((message) => ({ ...message, content: payload.content, status: "streaming" }));
        },
        onProgress: (payload) => {
          if (!isCurrent() || !["understand", "retrieve", "answer"].includes(payload?.stage)) return;
          updateMessage(message => ({ ...message, ragStage: payload.stage }));
        },
        onMessage: (payload) => {
          if (!isCurrent() || payload?.type !== "response" || typeof payload.delta !== "string") return;
          updateMessage((message) => ({ ...message, content: message.content + payload.delta }));
        },
        onSources: (payload) => {
          if (!isCurrent() || !Array.isArray(payload?.sources)) return;
          updateMessage((message) => ({ ...message, sources: payload.sources as Source[] }));
        },
        onFinish: () => { if (isCurrent()) { finish("done"); void get().fetchSessions(); } },
        onCancel: () => { if (isCurrent()) { finish("cancelled"); void get().fetchSessions(); } },
        onError: (error) => { if (isCurrent()) failStream(error.message); }
      });
      const isCurrent = () => get().isStreaming && get().streamAbort === stream.cancel;
      const timeoutStop = () => {
        clearTimeout(stopTimer);
        stopTimer = setTimeout(() => {
          if (!isCurrent() || !get().cancelRequested) return;
          const id = get().currentSessionId;
          finish("error", "停止响应超时，正在刷新消息");
          stream.cancel();
          toast.error("停止响应超时，正在刷新消息");
          if (id) void refreshHistory(id, ++historyVersion);
        }, 8000);
      };
      const requestStop = () => {
        const taskId = get().streamTaskId;
        if (!taskId || !isCurrent()) return;
        void stopTask(taskId).then(() => {
          if (isCurrent() && get().cancelRequested) timeoutStop();
        }).catch((error: Error) => {
          if (!isCurrent()) return;
          clearTimeout(stopTimer);
          set({ cancelRequested: false });
          toast.error(error.message || "停止生成失败，请重试");
        });
      };
      set({ streamAbort: stream.cancel });
      // The stop action is bound to this stream, including a request made before meta.
      activeStop = () => {
        if (!isCurrent() || get().cancelRequested) return;
        set({ cancelRequested: true });
        timeoutStop();
        if (get().streamTaskId) requestStop();
      };
      try {
        await stream.start();
      } catch (error) {
        if (!isCurrent()) return accepted;
        if (error instanceof StreamRequestError && error.code === "RAG_REQUEST_EXISTS") {
          const data = error.data as { conversationId?: string } | undefined;
          const id = data?.conversationId;
          finish("error", error.message);
          toast.error(error.message);
          if (id) {
            set({ currentSessionId: id, sessionNavigation: id, isCreatingNew: false, isLoading: true });
            void refreshHistory(id, ++historyVersion);
            void get().fetchSessions();
          }
        } else {
          const message = (error as Error).message || "生成失败";
          failStream(message);
          const id = get().currentSessionId;
          if (accepted && id) void refreshHistory(id, ++historyVersion, 0);
        }
      } finally {
        if (isCurrent()) finish("error", "连接已结束，但未收到生成终态");
      }
      return accepted;
    },
    cancelGeneration: () => activeStop?.()
  };
});

let activeStop: (() => void) | null = null;
