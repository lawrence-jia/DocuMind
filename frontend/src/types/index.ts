import type { UserPreferences } from "./preferences";

export type Role = "user" | "assistant";

export type FeedbackValue = "like" | "dislike" | null;

export type MessageStatus = "streaming" | "done" | "cancelled" | "error";

export interface User {
  userId: string;
  username?: string;
  role: string;
  token: string;
  avatar?: string;
  preferences?: UserPreferences;
}

export type CurrentUser = Omit<User, "token">;

export interface Session {
  id: string;
  title: string;
  lastTime?: string;
}

export interface SourceLocator {
  type?: string;
  page?: number;
  bbox?: number[];
  quote?: string;
  source_hash?: string;
  mapping?: string;
  partial?: boolean;
  [key: string]: unknown;
}

export interface Source {
  index: number;
  kbId: string | number;
  docId: string | number;
  /** 图谱引用可能仅关联文档，没有对应的分块。 */
  chunkId: string | number | null;
  sourceType?: string | null;
  sourceLocators?: SourceLocator[] | null;
  matchedChunkIds?: string[] | null;
  contextChunkIds?: string[] | null;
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

export interface ChatAttachment {
  id: string;
  name: string;
  fileType: string;
  mimeType: string;
  size: number;
  url: string;
  kind: "image" | "document";
  status: "parsing" | "ready" | "failed" | "expired" | "deleted";
  expiresAt?: string | null;
  errorMessage?: string | null;
}

export type RagStage = "understand" | "retrieve" | "answer";

export interface Message {
  ragStage?: RagStage;
  id: string;
  role: Role;
  content: string;
  images?: ChatAttachment[];
  attachments?: ChatAttachment[];
  thinking?: string;
  thinkingDuration?: number;
  isDeepThinking?: boolean;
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
