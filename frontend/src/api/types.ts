export interface User {
  userId: string
  username: string
  role: string
  avatar: string
  preferences: { theme: string; pageSize: number }
}
export interface Page<T> {
  records: T[]
  total: number
  size: number
  current: number
  pages: number
}
export interface Conversation {
  conversationId: string
  title: string
  lastTime: string
}
export interface Source {
  index: number
  docId: string
  docName: string
  chunkId: string
  snippet: string
  sourceLocators?: { page?: number; source_hash?: string }[]
}
export interface Attachment {
  id: string
  name: string
  status: string
  errorMessage?: string
}
export interface Entry {
  id: string
  content: string
  role: string
  status?: string
  sources?: Source[]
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
  documentCount: number
  collectionName: string
  initStatus: string
  initError: string
  keywordEnabled: boolean
  vectorEnabled: boolean
  updateTime: string
}
export interface Document {
  id: string
  docName: string
  kbId: string
  status: string
  publishedParseVersion?: number
  fileType: string
  fileSize: number
  enabled: boolean
  chunkCount: number
  parserEngine: string
  chunkStrategy: string
  processingStage: string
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
