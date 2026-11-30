import { api } from "@/services/api";
import type { KnowledgeBase } from "@/types";

export async function listKnowledgeBases() {
  return api.get<KnowledgeBase[], KnowledgeBase[]>("/rag/knowledge-bases");
}

export async function stopTask(taskId: string) {
  return api.post<void>(`/rag/v3/stop?taskId=${encodeURIComponent(taskId)}`);
}

export async function submitFeedback(messageId: string, vote: number) {
  return api.post<void>(`/conversations/messages/${messageId}/feedback`, {
    vote
  });
}

export async function cancelFeedback(messageId: string) {
  return api.delete<void>(`/conversations/messages/${messageId}/feedback`);
}

export async function uploadChatAttachment(file: File, signal?: AbortSignal) {
  const body = new FormData(); body.append("file", file);
  return api.post<unknown, import("@/types").ChatAttachment>("/chat/attachments", body, { timeout: 330000, signal });
}
export async function removeChatAttachment(id: string) {
  return api.delete<void>(`/chat/attachments/${encodeURIComponent(id)}`);
}
