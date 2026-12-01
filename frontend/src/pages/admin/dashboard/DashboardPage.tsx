import { useEffect, useMemo, useState, type ComponentType } from "react";
import { Activity, AlertCircle, Clock3, Database, FileText, Info, MessageSquare, RefreshCw, Users } from "lucide-react";
import { toast } from "sonner";

import { useThemeStore } from "@/stores/themeStore";
import { SimpleLineChart, type TrendSeries } from "@/components/admin/SimpleLineChart";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import type { DashboardKpi, DashboardOverview, DashboardPerformance } from "@/services/dashboardService";
import {
  USAGE_METRICS, WINDOW_LABELS, WINDOW_OPTIONS, formatDuration, formatNumber, formatPercent,
  formatTime, seriesForChart, type DashboardTimeWindow, type UsageMetric
} from "./dashboardModel";
import { useDashboardData } from "./useDashboardData";
import { FeedbackCard } from "./FeedbackCard";
import "./dashboard.css";

function MetricRail({ overview, loading }: { overview: DashboardOverview | null; loading: boolean }) {
  const kpis = overview?.kpis;
  const metrics: { label: string; kpi?: DashboardKpi; icon: ComponentType<{ className?: string }>; context: string; windowed?: boolean }[] = [
    { label: "活跃用户", kpi: kpis?.activeUsers, icon: Users, context: "窗口内发送用户消息的用户", windowed: true },
    { label: "新增会话", kpi: kpis?.sessions24h, icon: MessageSquare, context: "窗口内创建的会话", windowed: true },
    { label: "消息数", kpi: kpis?.messages24h, icon: Activity, context: "包含用户消息和助手占位消息", windowed: true },
    { label: "知识库", kpi: kpis?.totalKnowledgeBases, icon: Database, context: "当前知识库总数" },
    { label: "文档", kpi: kpis?.totalDocuments, icon: FileText, context: "当前文档总数" }
  ];
  return (
    <section className="dashboard-metrics" aria-label="核心指标">
      {metrics.map(({ label, kpi, icon: Icon, context, windowed }) => (
        <article className="dashboard-metric" key={label}>
          <div className="dashboard-metric__label"><Icon className="h-4 w-4" /><h2>{label}</h2></div>
          {loading ? <span className="dashboard-skeleton dashboard-metric__skeleton" /> : <p className="dashboard-metric__value">{formatNumber(kpi?.value)}</p>}
          <div className="dashboard-metric__comparison">
            {windowed && kpi?.deltaPct != null ? <span className="dashboard-delta">较上周期 {kpi.deltaPct > 0 ? "+" : ""}{formatPercent(kpi.deltaPct)}</span> : <span className="dashboard-delta dashboard-delta--empty">{windowed ? "暂无环比数据" : "当前总数"}</span>}
          </div>
          <p className="dashboard-metric__context">{context}</p>
        </article>
      ))}
    </section>
  );
}

function ChartBody({ series, loading, failed, height = 238, duration = false, percent = false, timeWindow }: {
  series: TrendSeries[]; loading: boolean; failed: boolean; height?: number; duration?: boolean; percent?: boolean; timeWindow: DashboardTimeWindow;
}) {
  const theme=useThemeStore(state=>state.theme);
  if (loading) return <div className="dashboard-chart-state" style={{ minHeight: height + 50 }} role="status">正在加载趋势数据</div>;
  if (failed || !series.some((item) => item.data.some((point) => point.value != null && Number.isFinite(point.value)))) {
    return <div className="dashboard-chart-state" style={{ minHeight: height + 50 }}>
      {failed ? <AlertCircle /> : <Activity />}
      <p>{failed ? "趋势暂时无法加载" : "暂无可展示的趋势数据"}</p>
      {failed ? <span>可使用页面上方的刷新重试。</span> : <span>缺失的数据点不会显示为零。</span>}
    </div>;
  }
  return <SimpleLineChart theme={theme} series={series} height={height} xAxisMode={timeWindow === "24h" ? "hour" : "date"} yAxisType={duration ? "duration" : percent ? "percent" : "number"} yAxisTickCount={4} />;
}

function ServiceQuality({ performance, loading }: { performance: DashboardPerformance | null; loading: boolean }) {
  const rows = [
    { label: "平均耗时", value: formatDuration(performance?.avgLatencyMs) },
    { label: "P95 耗时", value: formatDuration(performance?.p95LatencyMs) },
    { label: "成功率", value: formatPercent(performance?.successRate) },
    { label: "失败率", value: formatPercent(performance?.errorRate) },
    { label: "慢响应率（耗时超过 20 秒）", value: formatPercent(performance?.slowRate) }
  ];
  return <section className="dashboard-panel dashboard-quality" aria-labelledby="service-quality-title">
    <div className="dashboard-panel-heading"><div><h2 id="service-quality-title">问答任务表现</h2><p>仅统计已登记且终态为成功或失败的任务，排除取消任务。</p></div></div>
    <p className="dashboard-quality-caption">耗时从任务登记至完成。</p>
    <dl className="dashboard-quality-list">{rows.map(({ label, value }) => <div className="dashboard-quality-row" key={label}><dt>{label}</dt><dd>{loading ? <span className="dashboard-skeleton dashboard-success__skeleton" /> : <span>{value}</span>}</dd></div>)}</dl>
  </section>;
}

function UsageTabs({ selected, onChange }: { selected: UsageMetric; onChange: (value: UsageMetric) => void }) {
  return <div className="dashboard-usage-tabs" role="tablist" aria-label="使用趋势指标">
    {USAGE_METRICS.map((metric, index) => <button key={metric.value} type="button" role="tab" id={`usage-tab-${metric.value}`} aria-selected={selected === metric.value} aria-controls="usage-trend-panel" tabIndex={selected === metric.value ? 0 : -1} onClick={() => onChange(metric.value)} onKeyDown={(event) => {
      if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
      event.preventDefault();
      const next = event.key === "Home" ? 0 : event.key === "End" ? USAGE_METRICS.length - 1 : (index + (event.key === "ArrowRight" ? 1 : -1) + USAGE_METRICS.length) % USAGE_METRICS.length;
      onChange(USAGE_METRICS[next].value);
      document.getElementById(`usage-tab-${USAGE_METRICS[next].value}`)?.focus();
    }}>{metric.label}</button>)}
  </div>;
}

export function DashboardPage() {
  const { timeWindow, setTimeWindow, overview, performance, trends, loading, error, lastUpdated, dataWindow, refresh } = useDashboardData();
  const [usageMetric, setUsageMetric] = useState<UsageMetric>("messages");
  const [feedbackRevision, setFeedbackRevision] = useState(0);
  const displayedWindow = dataWindow || timeWindow;
  const windowLabel = WINDOW_LABELS[displayedWindow];
  const initialLoading = loading && !overview;
  const trendFailed = error === "趋势数据加载失败" || (!overview && !!error);
  const usageSeries = useMemo(() => seriesForChart(trends[usageMetric]), [trends, usageMetric]);
  const latencySeries = useMemo(() => seriesForChart(trends.latency), [trends.latency]);
  const qualitySeries = useMemo(() => seriesForChart(trends.quality, true), [trends.quality]);
  const usageUnit = USAGE_METRICS.find((metric) => metric.value === usageMetric)!.unit;
  useEffect(() => { if (error) toast.error(error); }, [error]);

  return <div className="dashboard-page">
    <header className="dashboard-page-header"><div><h1>知识服务总览</h1><p>查看知识库规模、使用情况与问答任务表现。</p></div></header>
    <div className="dashboard-toolbar">
      <div className="dashboard-window-options" role="group" aria-label="统计时间范围">{WINDOW_OPTIONS.map((option) => <button type="button" key={option.value} aria-pressed={timeWindow === option.value} disabled={loading} onClick={() => setTimeWindow(option.value)}>{option.label}</button>)}</div>
      <div className="dashboard-update"><span role="status" aria-live="polite">{loading ? "正在更新" : lastUpdated != null ? `快照时间 ${formatTime(lastUpdated)}` : "尚未获取快照时间"}</span><Button variant="outline" size="sm" onClick={() => { void refresh(); setFeedbackRevision((revision) => revision + 1); }} disabled={loading} aria-label="刷新看板"><RefreshCw className={cn("h-3.5 w-3.5", loading && "animate-spin")} />刷新</Button></div>
    </div>
    {error ? <div className="dashboard-error" role="alert"><AlertCircle className="h-4 w-4 shrink-0" /><div><strong>{error}</strong><p>{error === "趋势数据加载失败" ? "概览指标已更新，趋势暂不可用。请稍后刷新重试。" : overview ? `下方保留${windowLabel}的上次成功数据，请刷新重试。` : "尚未获得服务数据，请稍后刷新重试。"}</p></div></div> : null}
    <div className="dashboard-data" aria-busy={loading} data-refreshing={loading && !!overview}>
      <div className="dashboard-scope"><span>{windowLabel}</span><span>使用与任务指标按窗口统计；知识库和文档为当前总数</span></div>
      <MetricRail overview={overview} loading={initialLoading} />
      <FeedbackCard revision={feedbackRevision} />
      <div className="dashboard-primary-grid">
        <section className="dashboard-panel dashboard-usage" aria-labelledby="usage-title">
          <div className="dashboard-panel-heading"><div><h2 id="usage-title">使用趋势</h2><p>按所选时间窗口观察使用情况。</p></div><Activity className="h-4 w-4 text-muted-foreground" /></div>
          <UsageTabs selected={usageMetric} onChange={setUsageMetric} />
          <div className="dashboard-chart-meta"><span>{windowLabel}</span><span>单位：{usageUnit}</span></div>
          <div id="usage-trend-panel" role="tabpanel" aria-labelledby={`usage-tab-${usageMetric}`}><ChartBody series={usageSeries} timeWindow={displayedWindow} loading={initialLoading} failed={trendFailed} height={264} /></div>
        </section>
        <ServiceQuality performance={performance} loading={initialLoading} />
      </div>
      <section className="dashboard-diagnostics" aria-labelledby="diagnostics-title">
        <div className="dashboard-section-heading"><div><h2 id="diagnostics-title">任务趋势</h2><p>按时间观察终态问答任务的耗时和比例。</p></div><span>{windowLabel}</span></div>
        <div className="dashboard-diagnostic-grid">
          <section className="dashboard-panel" aria-labelledby="latency-title"><div className="dashboard-panel-heading"><div><h3 id="latency-title">平均耗时趋势</h3><p>从登记到完成，单位随数值换算。</p></div><Clock3 className="h-4 w-4 text-muted-foreground" /></div><ChartBody series={latencySeries} timeWindow={displayedWindow} loading={initialLoading} failed={trendFailed} duration height={190} /></section>
          <section className="dashboard-panel" aria-labelledby="quality-trend-title"><div className="dashboard-panel-heading"><div><h3 id="quality-trend-title">失败率与慢响应率趋势</h3><p>仅展示可用的数据点。</p></div><Activity className="h-4 w-4 text-muted-foreground" /></div><ChartBody series={qualitySeries} timeWindow={displayedWindow} loading={initialLoading} failed={trendFailed} percent height={190} /></section>
        </div>
      </section>
    </div>
    <footer className="dashboard-footnote"><Info className="h-3.5 w-3.5" /><p>统计排除已软删除的用户、会话及消息；知识库和文档总数也排除已软删除数据。历史结果会随删除变化。缓存有效期为 60 秒，刷新可能返回同一快照。</p></footer>
  </div>;
}
