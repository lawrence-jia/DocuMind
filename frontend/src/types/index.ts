export type Role = "user" | "assistant";

export type FeedbackValue = "like" | "dislike" | null;

export type MessageStatus = "streaming" | "done" | "cancelled" | "error";

export interface User {
  userId: string;
  username?: string;
  role: string;
  token: string;
  avatar?: string;
}

export type CurrentUser = Omit<User, "token">;

export interface Session {
  id: string;
  title: string;
  lastTime?: string;
}

export interface Source {
  index: number;
  kbId: string | number;
  docId: string | number;
  /** 图谱引用可能仅关联文档，没有对应的分块。 */
  chunkId: string | number | null;
  sourceType?: string | null;
  evidenceId?: string | number | null;
  docName?: string | null;
  fileType?: string | null;
  snippet: string;
  distance: number | null;
}

export interface KnowledgeBase {
  id: string | number;
  name: string;
}

export interface Message {
  id: string;
  role: Role;
  content: string;
  thinking?: string;
  thinkingDuration?: number;
  isDeepThinking?: boolean;
  isThinking?: boolean;
  createdAt?: string;
  feedback?: FeedbackValue;
  status?: MessageStatus;
  sources?: Source[];
  taskId?: string | null;
  errorCode?: string | null;
  errorMessage?: string | null;
}

export interface StreamMetaPayload {
  conversationId: string;
  taskId: string;
  messageId: string | number;
}

export interface MessageDeltaPayload {
  type: string;
  delta: string;
}

export interface CompletionPayload {
  conversationId: string;
  taskId: string;
  messageId: string | number;
  status: "SUCCESS" | "CANCELLED";
}
