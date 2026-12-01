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

export interface RuntimeOverview {
  build: { name: string; version: string | null; buildTime: string | null; revision: string | null; sourceDirty: string; startedAt: number; javaVersion: string };
  targetSchemaVersion: string;
  database: { type: string; origin: string | null; credentialsConfigured: boolean };
  redis: { type: string; host: string; port: number; authenticationConfigured: boolean };
  messageQueue: { type: string; origins: string[] };
  storage: { type: string; origin: string | null; publicOrigin: string | null; documentBucket: string; assetBucket: string; region: string | null };
}
export interface DependencyCheck { name: string; status: string; checkedAt: number; durationMs: number; error: string | null; details: { schemaState?: string; schemaVersion?: string; migratedAt?: string; check?: string; registeredBrokers?: number } }
export interface RuntimeHealth { status: string; checkedAt: number; cached: boolean; checks: DependencyCheck[] }
export async function getRuntimeOverview() {return api.get<RuntimeOverview,RuntimeOverview>("/admin/system");}
export async function getRuntimeHealth() {return api.get<RuntimeHealth,RuntimeHealth>("/admin/system/health");}

export async function getSystemSettings(): Promise<SystemSettings> {
  return api.get<SystemSettings, SystemSettings>("/rag/settings");
}

export interface IndexStorageQuota {
  quotaBytes: number;
  usedBytes: number;
  reservedBytes: number;
}

export const getIndexStorageQuota = () =>
  api.get<unknown, IndexStorageQuota>("/knowledge-base/storage-quota");

export const updateIndexStorageQuota = (quotaBytes: number) =>
  api.put<unknown, IndexStorageQuota>("/knowledge-base/storage-quota", { quotaBytes });
