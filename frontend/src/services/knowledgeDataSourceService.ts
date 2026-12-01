import { api } from "@/services/api";

export type DataSourceKind = "urls" | "feed";
export type SyncStatus = "queued" | "running" | "success" | "partial" | "failed";

export interface DataSourceSettings {
  name: string;
  kind: DataSourceKind;
  addresses: string;
  intervalMinutes: number;
  paused: boolean;
}

export interface SyncRun {
  id: string;
  trigger: "manual" | "schedule";
  status: SyncStatus;
  createTime: string;
  startedAt?: string;
  finishedAt?: string;
  imported: number;
  updated: number;
  skipped: number;
  failed: number;
  message?: string;
}

export interface KnowledgeDataSource extends DataSourceSettings {
  id: string;
  nextSyncAt?: string;
  latestRun?: SyncRun;
}

const base = (kbId: string) => `/knowledge-base/${encodeURIComponent(kbId)}/data-sources`;
const source = (kbId: string, id: string) => `${base(kbId)}/${encodeURIComponent(id)}`;

export const listDataSources = (kbId: string) =>
  api.get<unknown, KnowledgeDataSource[]>(base(kbId));

export const createDataSource = (kbId: string, settings: DataSourceSettings) =>
  api.post<unknown, KnowledgeDataSource>(base(kbId), settings);

export const updateDataSource = (kbId: string, id: string, settings: DataSourceSettings) =>
  api.put<unknown, void>(source(kbId, id), settings);

export const deleteDataSource = (kbId: string, id: string) =>
  api.delete<unknown, void>(source(kbId, id));

export const syncDataSource = (kbId: string, id: string) =>
  api.post<unknown, SyncRun>(`${source(kbId, id)}/sync`);

export const listDataSourceRuns = (kbId: string, id: string) =>
  api.get<unknown, SyncRun[]>(`${source(kbId, id)}/runs`);
