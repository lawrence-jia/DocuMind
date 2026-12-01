import { api } from "@/services/api";
import type { PageResult } from "@/services/knowledgeService";

export type DashboardKpi = {
  value: number;
  delta?: number | null;
  deltaPct?: number | null;
};

export type DashboardOverview = {
  window: string;
  compareWindow: string;
  updatedAt: number;
  kpis: {
    totalKnowledgeBases: DashboardKpi;
    totalDocuments: DashboardKpi;
    totalUsers: DashboardKpi;
    activeUsers: DashboardKpi;
    totalSessions: DashboardKpi;
    sessions24h: DashboardKpi;
    totalMessages: DashboardKpi;
    messages24h: DashboardKpi;
  };
};

export type DashboardPerformance = {
  window: string;
  avgLatencyMs: number | null;
  p95LatencyMs: number | null;
  successRate: number | null;
  errorRate: number | null;
  noDocRate: number | null;
  slowRate: number | null;
};

export type DashboardTrendPoint = {
  ts: number;
  value: number | null;
};

export type DashboardTrendSeries = {
  name: string;
  data: DashboardTrendPoint[];
};

export type DashboardTrends = {
  metric: string;
  window: string;
  granularity: string;
  series: DashboardTrendSeries[];
};

export type DashboardFeedback = {
  likes: number;
  dislikes: number;
  approvalRate: number | null;
  page: PageResult<{ id: string; messageId: string; vote: 1 | -1; votedAt: string }>;
};

export const getDashboardFeedback = (current: number) =>
  api.get<unknown, DashboardFeedback>("/admin/dashboard/feedback", { params: { current } });

export async function getDashboardOverview(window: string = "24h"): Promise<DashboardOverview> {
  return api.get<DashboardOverview, DashboardOverview>("/admin/dashboard/overview", {
    params: { window }
  });
}

export async function getDashboardPerformance(window: string = "24h"): Promise<DashboardPerformance> {
  return api.get<DashboardPerformance, DashboardPerformance>("/admin/dashboard/performance", {
    params: { window }
  });
}

export async function getDashboardTrends(
  metric: string,
  window: string = "7d",
  granularity: string = "day"
): Promise<DashboardTrends> {
  return api.get<DashboardTrends, DashboardTrends>("/admin/dashboard/trends", {
    params: { metric, window, granularity }
  });
}
