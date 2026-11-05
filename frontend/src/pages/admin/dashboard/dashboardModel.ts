import type { TrendSeries } from "@/components/admin/SimpleLineChart";
import type { DashboardTrends } from "@/services/dashboardService";

export type DashboardTimeWindow = "24h" | "7d" | "30d";
export type UsageMetric = "messages" | "sessions" | "activeUsers";
export type DashboardTrendBundle = Record<UsageMetric | "latency" | "quality", DashboardTrends | null>;

export const WINDOW_OPTIONS: { value: DashboardTimeWindow; label: string }[] = [
  { value: "24h", label: "过去 24 小时" },
  { value: "7d", label: "近 7 天" },
  { value: "30d", label: "近 30 天" }
];
export const WINDOW_LABELS: Record<DashboardTimeWindow, string> = {
  "24h": "过去 24 小时", "7d": "近 7 天", "30d": "近 30 天"
};
export const USAGE_METRICS: { value: UsageMetric; label: string; unit: string }[] = [
  { value: "messages", label: "消息", unit: "条" },
  { value: "sessions", label: "新增会话", unit: "个" },
  { value: "activeUsers", label: "活跃用户", unit: "人" }
];
export const EMPTY_TRENDS: DashboardTrendBundle = {
  sessions: null, messages: null, activeUsers: null, latency: null, quality: null
};
export const getTrendGranularity = (window: DashboardTimeWindow) => window === "24h" ? "hour" : "day";
export const formatPercent = (value?: number | null) =>
  value == null || !Number.isFinite(value) ? "—" : `${value.toFixed(1)}%`;
export const formatNumber = (value?: number | null) =>
  value == null || !Number.isFinite(value) ? "—" : value.toLocaleString("zh-CN");
export const formatDuration = (value?: number | null) =>
  value == null || !Number.isFinite(value) ? "—" : value < 1000 ? `${Math.round(value)}ms` : `${(value / 1000).toFixed(2)}s`;
export const formatTime = (timestamp: number | null) =>
  timestamp == null || !Number.isFinite(timestamp) || Number.isNaN(new Date(timestamp).getTime())
    ? "—"
    : new Date(timestamp).toLocaleString("zh-CN", { year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false });

// Preserve null points so the chart displays gaps rather than interpolating them.
export function seriesForChart(trend: DashboardTrends | null, quality = false): TrendSeries[] {
  return (trend?.series || []).map((series) => {
    const name = series.name.toLowerCase();
    let tone: TrendSeries["tone"] = "neutral";
    let lineStyle: TrendSeries["lineStyle"] = "dashed";
    if (!quality && trend?.series.length === 1) {
      tone = "brand";
      lineStyle = "solid";
    } else if (/错误|error/.test(name)) {
      tone = "primary";
      lineStyle = "solid";
    } else if (/慢|slow/.test(name)) {
      tone = "success";
    }
    const labels: Record<string, string> = { sessions: "新增会话", messages: "消息", activeusers: "活跃用户", avglatency: "平均耗时", error: "失败率", slow: "慢响应率" };
    const interval = trend?.granularity === "hour" ? 3_600_000 : trend?.granularity === "day" ? 86_400_000 : 0;
    const sorted = [...series.data].sort((a, b) => a.ts - b.ts);
    const data: typeof series.data = [];
    for (const point of sorted) {
      const previous = data[data.length - 1];
      // A missing bucket is a gap, not a zero or a continuous measurement.
      if (interval && previous && point.ts - previous.ts > interval * 1.5) {
        data.push({ ts: previous.ts + interval, value: null });
      }
      data.push(point);
    }
    return { ...series, name: labels[name] || series.name, data, tone, lineStyle };
  });
}
