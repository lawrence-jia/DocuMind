import type { UserPreferences } from "./preferences";

export type Role = "user" | "assistant";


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
  /** 兼容历史无分块引用快照，chunkId 可能为空。 */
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
  createdAt?: string;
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

export interface StreamSnapshotPayload {
  taskId: string;
  content: string;
  sequence: number;
}

export interface MessageDeltaPayload {
  type: string;
  delta: string;
  sequence?: number;
}

export interface CompletionPayload {
  conversationId: string;
  taskId: string;
  messageId: string | number;
  status: "SUCCESS" | "CANCELLED";
}
