export interface User {
  userId: string
  username: string
  role: string
  avatar: string | null
  preferences: { theme: string; pageSize: number }
}
export interface Page<T> {
  records: T[]
  total: number
  current: number
}
export interface Conversation {
  conversationId: string
  title: string
}
export interface Source {
  index: number
  docId: string
  docName: string
  chunkId: string
  fileType?: string
  snippet: string
  sourceLocators?: { page?: number; source_hash?: string }[]
}
export interface Attachment {
  id: string
  name: string
  kind: 'document' | 'image'
  size: number
  url: string
  expiresAt?: string | number | null
  status: string
  errorMessage?: string
}
export interface Entry {
  id: string
  content: string
  role: string
  status?: string
  sources?: Source[]
  images?: Attachment[]
  attachments?: Attachment[]
  taskId?: string
  errorMessage?: string
}
export interface Scope {
  id: string
  name: string
}
export interface Library extends Scope {
  fallbackPolicy?: 'STRICT_ABSTAIN' | 'GENERAL_FALLBACK'
  embeddingModel?: string | null
  documentCount: number
  initStatus: string
  initError: string
  keywordEnabled: boolean
  vectorEnabled: boolean
  updateTime: string
}
export interface RagSettings {
  upload: { maxFileSize: number; maxRequestSize: number }
  rag: { default: { dimension: number } }
  ai: {
    embedding: {
      defaultModel: string | null
      candidates: {
        id: string
        model: string
        enabled: boolean
        dimension: number | null
        serviceOrigin: string | null
      }[]
    }
  }
}
export interface Document {
  id: string
  docName: string
  kbId: string
  status: string
  publishedParseVersion?: number
  enabled: boolean
  chunkCount: number
  parserEngine: string
  chunkStrategy: string
  lifecycleStatus: string
  updateTime: string
}
export type AnswerMode = 'QUICK' | 'AGENT'
export interface Draft {
  mode?: AnswerMode
  question: string
  direct: boolean
  ids: string[]
  attachments: Attachment[]
}
export type Drafts = Map<string, Draft>
