import { api } from "@/services/api";

export interface SystemSettings {
  upload: {
    maxFileSize: number;
    maxRequestSize: number;
  };
  rag: {
    default: { dimension: number };
    retrieval: {
      topK: number;
      maxDistance: number;
      maxContextChars: number;
      maxInputBytes: number;
      maxOutputTokens: number;
    };
    queryRewrite: { enabled: boolean; maxSearchQuestions: number };
    memory: {
      historyKeepTurns: number;
      maxHistoryChars: number;
      summaryEnabled: boolean;
      summaryStartTurns: number;
      summaryMaxChars: number;
    };
    execution: {
      maxConcurrentTasks: number;
      maxQueuedTasks: number;
      taskTimeoutSeconds: number;
      maxAnswerChars: number;
    };
  };
  ai: {
    chat: { defaultModel: string | null; candidates: ChatModelCandidate[] };
    embedding: { defaultModel: string | null; candidates: ModelCandidate[] };
  };
}

export interface ChatModelCandidate {
  id: string;
  protocol: string | null;
  model: string | null;
  serviceOrigin: string | null;
  enabled: boolean | null;
  apiKeyConfigured: boolean;
}

export interface ModelCandidate {
  id: string;
  provider: string;
  model: string;
  serviceOrigin?: string | null;
  dimension?: number | null;
  priority?: number | null;
  enabled?: boolean | null;
}

export async function getSystemSettings(): Promise<SystemSettings> {
  return api.get<SystemSettings, SystemSettings>("/rag/settings");
}
