import { api } from "@/services/api";
import type { Source, ChatAttachment } from "@/types";

export interface ConversationVO {
  conversationId: string;
  title: string;
  lastTime?: string;
}

export interface ConversationMessageVO {
  id: number | string;
  conversationId: string;
  role: string;
  content: string;
  images?: ChatAttachment[];
  attachments?: ChatAttachment[];
  thinkingContent?: string | null;
  thinkingDuration?: number | null;
  vote: number | null;
  createTime?: string;
  sources?: Source[] | null;
  taskId?: string | null;
  status?: "RUNNING" | "SUCCESS" | "FAILED" | "CANCELLED" | null;
  errorCode?: string | null;
  errorMessage?: string | null;
}

export async function listSessions() {
  return api.get<ConversationVO[], ConversationVO[]>("/conversations");
}

export async function deleteSession(conversationId: string) {
  return api.delete<void>(`/conversations/${conversationId}`);
}

export async function renameSession(conversationId: string, title: string) {
  return api.put<void>(`/conversations/${conversationId}`, { title });
}

export async function listMessages(conversationId: string) {
  return api.get<ConversationMessageVO[], ConversationMessageVO[]>(`/conversations/${conversationId}/messages`);
}
