import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useParams } from "react-router-dom";
import {
  AlertTriangle,
  ArrowLeft,
  CheckCircle2,
  RefreshCw,
  XCircle,
  Loader2,
  Activity,
  Clock,
  Zap,
  User,
  Calendar,
  Hash,
  X,
  Copy
} from "lucide-react";
import { toast } from "sonner";

import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { cn } from "@/lib/utils";
import { getRagTraceDetail, type RagTraceDetail } from "@/services/ragTraceService";
import { getErrorMessage } from "@/utils/error";
import {
  clamp,
  formatDateTime,
  formatDuration,
  isTraceRoot,
  isTraceStage,
  nodeTypeChipClass,
  normalizeStatus,
  prettifyNodeName,
  resolveNodeDuration,
  statusBadgeVariant,
  statusLabel,
  toTimestamp,
  type TimelineNode
} from "@/pages/admin/traces/traceUtils";

// ============ 工具函数 ============

const decodeTraceId = (value?: string): string => {
  if (!value) return "";
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
};

const copyToClipboard = (text: string, label: string) => {
  navigator.clipboard.writeText(text).then(() => {
    toast.success(`${label} 已复制`);
  }).catch(() => {
    toast.error("复制失败");
  });
};

// ============ 状态颜色 ============

type StatusType = "success" | "failed" | "running" | "default";

const STATUS_COLORS: Record<StatusType, { dot: string; bar: string }> = {
  success: { dot: "bg-emerald-500", bar: "bg-emerald-400" },
  failed: { dot: "bg-red-500", bar: "bg-red-400" },
  running: { dot: "bg-amber-500", bar: "bg-amber-400" },
  default: { dot: "bg-slate-300", bar: "bg-slate-300" }
};

const getStatusColors = (status?: string | null) => {
  const normalized = normalizeStatus(status) as StatusType;
  return STATUS_COLORS[normalized] || STATUS_COLORS.default;
};

// ============ 子组件 ============

function MetricItem({
                      icon: Icon,
                      label,
                      value,
                      variant = "default"
                    }: {
  icon: React.ComponentType<{ className?: string }>;
  label: string;
  value: string | number;
  variant?: "default" | "success" | "error" | "warning" | "primary";
}) {
  const styles = {
    default: "text-slate-600",
    success: "text-emerald-600",
    error: "text-red-600",
    warning: "text-amber-600",
    primary: "text-brand-600"
  };

  return (
      <div className="flex items-center gap-2 px-4 py-3">
        <Icon className={cn("h-4 w-4", styles[variant])} />
        <span className="text-lg font-semibold text-foreground">{value}</span>
        <span className="text-xs text-slate-500">{label}</span>
      </div>
  );
}

function TimeScale({ totalMs }: { totalMs: number }) {
  const ticks = [0, 25, 50, 75, 100];
  return (
      <div className="relative h-6 border-b border-slate-200">
        {ticks.map((percent) => (
            <div
                key={percent}
                className="absolute top-0 bottom-0 flex flex-col items-center"
                style={{ left: `${percent}%`, transform: "translateX(-50%)" }}
            >
              <div className="w-px h-2 bg-slate-300" />
              <span className="text-[10px] text-slate-400 mt-0.5">
            {formatDuration((totalMs * percent) / 100)}
          </span>
            </div>
        ))}
      </div>
  );
}

function WaterfallRow({
                        node,
                        nodeDisplayName,
                        nodeStatus,
                        isTopSlowest,
                        isSelected,
                        isRoot,
                        onSelect
                      }: {
  node: TimelineNode & {
    depthValue: number;
    resolvedDurationMs: number;
    offsetMs: number;
    leftPercent: number;
    widthPercent: number;
  };
  nodeDisplayName: string;
  nodeStatus: string | null;
  isTopSlowest?: boolean;
  isSelected?: boolean;
  isRoot?: boolean;
  onSelect?: () => void;
}) {
  const colors = getStatusColors(nodeStatus);
  const depth = isRoot ? 0 : Math.min(Math.max(node.depthValue - 1, 0), 6);
  const clickable = !!onSelect;

  return (
      <div
          onClick={onSelect}
          role={clickable ? "button" : undefined}
          tabIndex={clickable ? 0 : undefined}
          aria-pressed={clickable ? isSelected : undefined}
          onKeyDown={(event) => { if (clickable && (event.key === "Enter" || event.key === " ")) { event.preventDefault(); onSelect?.(); } }}
          className={cn(
              "grid grid-cols-[minmax(180px,1fr)_120px_2fr_100px] gap-4 px-4 py-2.5 transition-colors group",
              clickable && "cursor-pointer hover:bg-slate-50/80",
              isRoot && "bg-brand-50/40 border-b border-brand-100",
              isTopSlowest && !isSelected && !isRoot && "bg-amber-50/40",
              isSelected && "bg-brand-50/60 ring-1 ring-inset ring-brand-200"
          )}
      >
        <div className="flex items-center gap-1.5 min-w-0">
          {depth > 0 && (
              <div className="flex items-stretch self-stretch shrink-0">
                {Array.from({ length: depth }).map((_, idx) => {
                  const isLast = idx === depth - 1;
                  return (
                      <span
                          key={idx}
                          className={cn(
                              "w-4 border-slate-200",
                              "border-l",
                              isLast && "border-b"
                          )}
                          style={{ marginTop: isLast ? -10 : 0 }}
                      />
                  );
                })}
              </div>
          )}
          <span className={cn(
              "h-2 w-2 rounded-full shrink-0 transition-transform group-hover:scale-125",
              colors.dot
          )} />
          <span
              className={cn(
                  "truncate",
                  isRoot ? "text-sm font-semibold text-brand-900" : "text-sm text-slate-700"
              )}
              title={nodeDisplayName}
          >
            {nodeDisplayName}
          </span>
          {isTopSlowest && !isRoot && (
              <Zap className="h-3 w-3 text-amber-500 shrink-0" />
          )}
        </div>

        <div className="flex items-center">
          <span
              className={cn("text-xs px-2 py-0.5 rounded truncate font-medium", nodeTypeChipClass(node.nodeType))}
              title={node.nodeType || "-"}
          >
            {node.nodeType || "-"}
          </span>
        </div>

        <div className="flex items-center">
          <div className="relative w-full h-6 bg-slate-50 rounded overflow-hidden">
            {[25, 50, 75].map(p => (
                <div
                    key={p}
                    className="absolute top-0 bottom-0 w-px bg-slate-200"
                    style={{ left: `${p}%` }}
                />
            ))}
            <div
                className={cn(
                    "absolute top-1 bottom-1 rounded transition-all",
                    colors.bar,
                    "group-hover:brightness-110"
                )}
                style={{
                  left: `${node.leftPercent}%`,
                  width: `${Math.max(node.widthPercent, 0.5)}%`,
                  minWidth: "4px"
                }}
                title={`${nodeDisplayName} - ${formatDuration(node.resolvedDurationMs)}`}
            />
          </div>
        </div>

        <div className="text-right">
          <p className="text-sm font-medium text-slate-700">
            {formatDuration(node.resolvedDurationMs)}
          </p>
          <p className="text-[10px] text-slate-400">
            @{formatDuration(node.offsetMs)}
          </p>
        </div>
      </div>
  );
}

function NodeDetailCard({
                          node,
                          onClose
                        }: {
  node: TimelineNode | RagTraceDetail["nodes"][number];
  onClose: () => void;
}) {
  const nodeStatus = normalizeStatus(node.status);
  const displayName = prettifyNodeName(node.nodeName || node.methodName || node.nodeId);
  const durationMs = resolveNodeDuration(node);

  return (
      <Card>
        <CardHeader className="py-3 px-4">
          <div className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2 min-w-0">
              <CardTitle className="text-sm font-medium text-slate-700 truncate" title={displayName}>
                {displayName}
              </CardTitle>
              <Badge variant={statusBadgeVariant(node.status)} className="text-xs">
                {statusLabel(node.status)}
              </Badge>
              <span className={cn(
                  "text-xs px-2 py-0.5 rounded font-medium",
                  nodeTypeChipClass(node.nodeType)
              )}>
                {node.nodeType || "-"}
              </span>
            </div>
            <Button
                variant="ghost"
                size="sm"
                onClick={onClose}
                aria-label="关闭节点详情"
                className="h-7 px-2 text-slate-500 hover:text-slate-800"
            >
              <X className="h-4 w-4" />
            </Button>
          </div>
        </CardHeader>
        <CardContent className="px-4 pb-4 pt-0 space-y-3">
          <div className="grid grid-cols-1 md:grid-cols-2 gap-x-6 gap-y-2 text-xs">
            <DetailField label="Node Id" value={node.nodeId} mono copyable />
            <DetailField label="Parent Node Id" value={node.parentNodeId || "-"} mono copyable={!!node.parentNodeId} />
            <DetailField label="耗时" value={formatDuration(durationMs)} highlight={nodeStatus === "failed" ? "error" : "primary"} />
            <DetailField label="深度" value={String(node.depth ?? 0)} />
            <DetailField label="开始时间" value={formatDateTime(node.startTime ?? undefined)} />
            <DetailField label="结束时间" value={formatDateTime(node.endTime ?? undefined)} />
            {node.className && <DetailField label="类" value={node.className} mono />}
            {node.methodName && <DetailField label="方法" value={node.methodName} mono />}
          </div>
          {node.errorMessage && (
              <div className="flex items-start gap-2 p-3 bg-red-50 border border-red-200 rounded-lg">
                <AlertTriangle className="h-4 w-4 text-red-500 shrink-0 mt-0.5" />
                <div className="text-xs">
                  <p className="font-medium text-red-800 mb-1">错误信息</p>
                  <p className="text-red-700 whitespace-pre-wrap break-all">{node.errorMessage}</p>
                </div>
              </div>
          )}
          {node.extraData && (
              <div>
                <p className="text-xs font-medium text-slate-500 mb-1">额外数据</p>
                <pre className="text-xs bg-slate-50 border border-slate-200 rounded p-2 overflow-x-auto whitespace-pre-wrap break-all text-slate-700">
                  {tryPrettyJson(node.extraData)}
                </pre>
              </div>
          )}
        </CardContent>
      </Card>
  );
}

function StageList({
  title, nodes, emptyText, activeNodeId, onSelect
}: {
  title: string;
  nodes: RagTraceDetail["nodes"];
  emptyText: string;
  activeNodeId: string | null;
  onSelect: (nodeId: string) => void;
}) {
  return (
    <Card>
      <CardHeader className="px-4 py-3">
        <CardTitle>{title}</CardTitle>
      </CardHeader>
      <CardContent className="p-0">
        {nodes.length ? (
          <ul className="divide-y divide-border/60">
            {nodes.map((node) => (
              <li key={node.nodeId}>
                <button
                  type="button"
                  aria-pressed={node.nodeId === activeNodeId}
                  onClick={() => onSelect(node.nodeId)}
                  className="flex w-full items-start justify-between gap-3 px-4 py-2.5 text-left hover:bg-muted/60 aria-pressed:bg-brand-50"
                >
                  <span className="min-w-0">
                    <span className="block break-words font-medium">
                      {prettifyNodeName(node.nodeName || node.methodName || node.nodeId)}
                    </span>
                    {node.errorMessage && (
                      <span className="line-clamp-2 break-words text-xs text-red-700">
                        {node.errorMessage}
                      </span>
                    )}
                  </span>
                  <span className="shrink-0 text-xs tabular-nums text-muted-foreground">
                    {node.durationMs != null || node.endTime ? formatDuration(resolveNodeDuration(node)) : "—"}
                  </span>
                </button>
              </li>
            ))}
          </ul>
        ) : (
          <p className="px-4 py-3 text-sm text-muted-foreground">{emptyText}</p>
        )}
      </CardContent>
    </Card>
  );
}

function DetailField({
                       label,
                       value,
                       mono,
                       copyable,
                       highlight
                     }: {
  label: string;
  value: string;
  mono?: boolean;
  copyable?: boolean;
  highlight?: "primary" | "error";
}) {
  const highlightClass = highlight === "error"
      ? "text-red-600 font-medium"
      : highlight === "primary"
          ? "text-brand-600 font-medium"
          : "text-slate-700";
  return (
      <div className="flex items-center gap-2 min-w-0">
        <span className="text-slate-500 shrink-0">{label}</span>
        <span
            className={cn(
                "truncate",
                mono && "font-mono",
                highlightClass,
                copyable && "cursor-pointer hover:text-brand-600 transition-colors"
            )}
            title={value}
            onClick={copyable ? () => copyToClipboard(value, label) : undefined}
        >
          {value}
        </span>
        {copyable && (
            <Copy className="h-3 w-3 text-slate-300 shrink-0" />
        )}
      </div>
  );
}

function tryPrettyJson(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

// ============ 主组件 ============

export function RagTraceDetailPage() {
  const params = useParams<{ traceId: string }>();
  const traceId = decodeTraceId(params.traceId);
  const detailRequestRef = useRef(0);
  const [detail, setDetail] = useState<RagTraceDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [activeNodeId, setActiveNodeId] = useState<string | null>(null);
  const pageRef = useRef<HTMLDivElement>(null);
  const nodeDetailRef = useRef<HTMLDivElement>(null);

  const loadDetail = async (nextTraceId: string) => {
    if (!nextTraceId) return;
    const requestId = ++detailRequestRef.current;
    setDetailLoading(true);
    try {
      const result = await getRagTraceDetail(nextTraceId);
      if (detailRequestRef.current !== requestId) return;
      setDetail(result);
    } catch (error) {
      if (detailRequestRef.current !== requestId) return;
      toast.error(getErrorMessage(error, "加载链路详情失败"));
      console.error(error);
      setDetail(null);
    } finally {
      if (detailRequestRef.current !== requestId) return;
      setDetailLoading(false);
    }
  };

  useEffect(() => {
    if (!traceId) {
      detailRequestRef.current += 1;
      setDetail(null);
      setDetailLoading(false);
      return;
    }
    loadDetail(traceId);
  }, [traceId]);

  const selectedRun = detail?.run || null;

  useEffect(() => {
    if (selectedRun?.traceId === traceId) pageRef.current?.scrollIntoView({ block: "start" });
  }, [selectedRun?.traceId, traceId]);

  const timeline = useMemo(() => {
    const nodes = detail?.nodes || [];
    if (!nodes.length && !selectedRun) return { totalWindowMs: 0, nodes: [] as TimelineNode[] };
    const hasRoot = nodes.some(isTraceRoot);

    const normalized = nodes.map((node) => {
      const startTs = toTimestamp(node.startTime);
      const endTs = toTimestamp(node.endTime);
      const resolvedDurationMs = resolveNodeDuration(node);
      const depthValue = isTraceRoot(node) ? 0 : Math.max(1, node.depth ?? 1);
      const resolvedStartTs = startTs ?? 0;
      const resolvedEndTs = endTs ?? (resolvedStartTs > 0 ? resolvedStartTs + resolvedDurationMs : 0);
      return { ...node, depthValue, resolvedDurationMs, startTs: resolvedStartTs, endTs: resolvedEndTs };
    });

    const withTime = normalized.filter((item) => item.startTs > 0);
    const runStartTs = toTimestamp(selectedRun?.startTime);
    const baseStart = runStartTs
        ?? (withTime.length
            ? withTime.reduce((min, item) => Math.min(min, item.startTs), withTime[0].startTs)
            : Date.now());
    const runEndTs = toTimestamp(selectedRun?.endTime);
    const maxEnd = withTime.length
        ? withTime.reduce((max, item) => Math.max(max, item.endTs || item.startTs), withTime[0].endTs || withTime[0].startTs)
        : baseStart;
    const runDuration = Number(selectedRun?.durationMs ?? 0);
    const resolvedRunEnd = runEndTs ?? (runDuration > 0 ? baseStart + runDuration : maxEnd);
    const windowDuration = Math.max(resolvedRunEnd - baseStart, runDuration, maxEnd - baseStart, 1);

    const rootRow = selectedRun && !hasRoot
        ? {
          traceId: selectedRun.traceId,
          nodeId: "__root__",
          parentNodeId: null,
          depth: 0,
          nodeType: "ROOT",
          nodeName: selectedRun.traceName || "rag-stream-chat",
          className: null,
          methodName: selectedRun.entryMethod || null,
          status: selectedRun.status,
          errorMessage: selectedRun.errorMessage,
          durationMs: selectedRun.durationMs ?? null,
          startTime: selectedRun.startTime ?? null,
          endTime: selectedRun.endTime ?? null,
          extraData: null,
          depthValue: 0,
          resolvedDurationMs: selectedRun.durationMs ?? Math.max(0, resolvedRunEnd - baseStart),
          startTs: baseStart,
          endTs: resolvedRunEnd
        }
        : null;

    // 使用 parentNodeId 构建树，DFS 遍历确定显示顺序
    const childrenMap = new Map<string, typeof normalized>();
    const treeRoots: typeof normalized = [];

    for (const node of normalized) {
      const parentId = node.parentNodeId;
      if (!parentId) {
        treeRoots.push(node);
      } else {
        let siblings = childrenMap.get(parentId);
        if (!siblings) {
          siblings = [];
          childrenMap.set(parentId, siblings);
        }
        siblings.push(node);
      }
    }

    const sortSiblings = (list: typeof normalized) =>
        list.sort((a, b) => a.startTs - b.startTs || a.depthValue - b.depthValue);

    sortSiblings(treeRoots);
    for (const siblings of childrenMap.values()) {
      sortSiblings(siblings);
    }

    const ordered: typeof normalized = [];
    const dfsStack = [...treeRoots].reverse();
    while (dfsStack.length > 0) {
      const node = dfsStack.pop()!;
      ordered.push(node);
      const children = childrenMap.get(node.nodeId);
      if (children) {
        for (let i = children.length - 1; i >= 0; i--) {
          dfsStack.push(children[i]);
        }
      }
    }

    const orderedSet = new Set(ordered.map(n => n.nodeId));
    for (const node of normalized) {
      if (!orderedSet.has(node.nodeId)) {
        ordered.push(node);
      }
    }

    const rows = [
      ...(rootRow ? [rootRow] : []),
      ...ordered
    ].map((node) => {
      const offsetMs = node.startTs > 0 ? Math.max(0, node.startTs - baseStart) : 0;
      const leftPercent = clamp((offsetMs / windowDuration) * 100, 0, 99.2);
      const widthPercent = clamp(
          (Math.max(node.resolvedDurationMs, 1) / windowDuration) * 100,
          0.8,
          100 - leftPercent
      );
      return { ...node, offsetMs, leftPercent, widthPercent };
    });

    return { totalWindowMs: windowDuration, nodes: rows };
  }, [detail?.nodes, selectedRun]);

  const stats = useMemo(() => {
    const nodes = detail?.nodes || [];
    const stages = nodes.filter(isTraceStage);
    const failedStages = stages.filter((n) => {
      const status = normalizeStatus(n.status);
      return status === "failed" || status === "timeout";
    });
    const success = stages.filter((n) => normalizeStatus(n.status) === "success").length;
    const running = stages.filter((n) => normalizeStatus(n.status) === "running").length;
    const measured = stages.filter((n) => n.durationMs != null || n.endTime != null)
        .sort((a, b) => resolveNodeDuration(b) - resolveNodeDuration(a));
    const avgDuration = measured.length
        ? Math.round(measured.reduce((sum, stage) => sum + resolveNodeDuration(stage), 0) / measured.length)
        : null;

    const userTtftNode = nodes.find(n => (n.nodeType || "").toUpperCase() === "USER_TTFT");
    const llmTtftNode = nodes.find(n => (n.nodeType || "").toUpperCase() === "LLM_TTFT");
    const userTtft = detail?.run.ttftMs ?? (userTtftNode ? resolveNodeDuration(userTtftNode) : null);
    const ttftMs = userTtft ?? (llmTtftNode ? resolveNodeDuration(llmTtftNode) : null);
    const slowStages = measured.slice(0, 3);

    return { total: stages.length, failedStages, success, running, avgDuration, slowStages, ttftMs, hasUserTtft: userTtft != null };
  }, [detail]);

  const activeNode = useMemo(() => {
    if (!activeNodeId) return null;
    return detail?.nodes?.find(n => n.nodeId === activeNodeId) || null;
  }, [detail?.nodes, activeNodeId]);

  useEffect(() => {
    if (activeNode) nodeDetailRef.current?.scrollIntoView({ block: "nearest" });
  }, [activeNode]);

  const selectNode = (nodeId: string) => {
    setActiveNodeId((selected) => selected === nodeId ? null : nodeId);
  };

  if (detailLoading) {
    return (
        <div className="min-h-[400px] flex items-center justify-center">
          <div className="flex flex-col items-center gap-3 text-slate-500">
            <Loader2 className="h-8 w-8 animate-spin" />
            <p>加载链路详情中...</p>
          </div>
        </div>
    );
  }

  if (!traceId || !selectedRun) {
    return (
        <div className="space-y-6">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-1.5 text-sm">
              <Link to="/admin/traces" className="text-slate-500 hover:text-slate-700">
                链路追踪
              </Link>
              <span className="text-slate-300">/</span>
              <span className="text-slate-400">详情</span>
            </div>
            <Button
                asChild
                variant="outline"
                size="sm"
                className="text-slate-600 hover:text-slate-800"
            >
              <Link to="/admin/traces">
                <ArrowLeft className="mr-1.5 h-4 w-4" />
                返回列表
              </Link>
            </Button>
          </div>
          <div className="min-h-[300px] flex items-center justify-center">
            <div className="text-center text-slate-500">
              <AlertTriangle className="h-12 w-12 mx-auto mb-4 text-slate-300" />
              <p>{!traceId ? "缺少 Trace Id" : "暂无数据"}</p>
            </div>
          </div>
        </div>
    );
  }

  return (
      <div ref={pageRef} className="trace-detail-page min-w-0 scroll-mt-20 space-y-6 pb-8">
        {/* 标题栏 */}
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-3">
            <div className="flex items-center gap-1.5 text-sm">
              <Link
                  to="/admin/traces"
                  className="text-slate-500 hover:text-slate-700 transition-colors"
              >
                RAG 链路列表
              </Link>
              <span className="text-slate-300">/</span>
            </div>
            <div className="flex items-center gap-2">
              <h1 className="text-lg font-semibold text-slate-900">
                {selectedRun.traceName || "未命名链路"}
              </h1>
              <Badge variant={statusBadgeVariant(selectedRun.status)} className="text-xs">
                {statusLabel(selectedRun.status)}
              </Badge>
            </div>
          </div>

          {/* 右侧按钮组 */}
          <div className="flex items-center gap-2">
            <Button
                asChild
                variant="outline"
                size="sm"
                className="text-slate-600 hover:text-slate-800"
            >
              <Link to="/admin/traces">
                <ArrowLeft className="mr-1.5 h-4 w-4" />
                返回列表
              </Link>
            </Button>
            <Button
                variant="outline"
                size="sm"
                className="text-slate-600 hover:text-slate-800"
                onClick={() => loadDetail(traceId)}
                disabled={detailLoading}
            >
              <RefreshCw className={cn("mr-1.5 h-4 w-4", detailLoading && "animate-spin")} />
              刷新
            </Button>
          </div>
        </div>

        {/* 元信息 */}
        <div className="flex flex-wrap items-center gap-3 text-xs text-slate-500">
        <span
            className="font-mono cursor-pointer hover:text-slate-700 flex items-center gap-1 transition-colors"
            onClick={() => copyToClipboard(traceId, "Trace Id")}
            title="点击复制 Trace Id"
        >
          <Hash className="h-3 w-3" />
          {traceId.length > 28 ? `${traceId.slice(0, 12)}...${traceId.slice(-8)}` : traceId}
        </span>
          <span className="flex items-center gap-1">
          <Calendar className="h-3 w-3" />
            {formatDateTime(selectedRun.startTime ?? undefined)}
        </span>
          {(selectedRun.username || selectedRun.userId) && (
              <span className="flex items-center gap-1">
            <User className="h-3 w-3" />
                {selectedRun.username || selectedRun.userId}
          </span>
          )}
        </div>

        {selectedRun.question && (
          <p className="break-words text-sm text-foreground">{selectedRun.question}</p>
        )}

        {/* 错误提示 */}
        {selectedRun.errorMessage && (
            <div className="flex items-start gap-3 p-3 bg-red-50 border border-red-200 rounded-lg">
              <AlertTriangle className="h-4 w-4 text-red-500 shrink-0 mt-0.5" />
              <div className="text-sm">
                <span className="font-medium text-red-800">执行出错：</span>
                <span className="text-red-600 ml-1">{selectedRun.errorMessage}</span>
              </div>
            </div>
        )}

        {/* 指标条 */}
        <div className="grid grid-cols-2 overflow-hidden rounded-xl border border-border bg-white sm:grid-cols-3 xl:flex xl:flex-wrap xl:items-center">
          <MetricItem
              icon={Clock}
              label="总耗时"
              value={formatDuration(selectedRun.durationMs ?? undefined)}
              variant="primary"
          />
          {stats.ttftMs !== null && (
              <MetricItem
                  icon={Zap}
                  label={stats.hasUserTtft ? "首字延迟" : "LLM 首包"}
                  value={formatDuration(stats.ttftMs)}
                  variant={stats.hasUserTtft ? "primary" : "success"}
              />
          )}
          <MetricItem
              icon={Activity}
              label="执行阶段"
              value={stats.total}
          />
          <MetricItem
              icon={CheckCircle2}
              label="成功"
              value={stats.success}
              variant="success"
          />
          <MetricItem
              icon={XCircle}
              label="失败"
              value={stats.failedStages.length}
              variant={stats.failedStages.length ? "error" : "default"}
          />
          {stats.running > 0 && (
              <MetricItem
                  icon={Loader2}
                  label="运行中"
                  value={stats.running}
                  variant="warning"
              />
          )}
          <MetricItem
              icon={Zap}
              label="阶段平均耗时"
              value={formatDuration(stats.avgDuration)}
          />
        </div>

        <div className="grid gap-4 md:grid-cols-2">
          <StageList
            title="失败节点"
            nodes={stats.failedStages}
            emptyText="暂无失败节点"
            activeNodeId={activeNodeId}
            onSelect={selectNode}
          />
          <StageList
            title="耗时最长的节点"
            nodes={stats.slowStages}
            emptyText="暂无节点耗时"
            activeNodeId={activeNodeId}
            onSelect={selectNode}
          />
        </div>

        {activeNode && (
          <div ref={nodeDetailRef} className="scroll-mt-20">
            <NodeDetailCard
              node={activeNode}
              onClose={() => setActiveNodeId(null)}
            />
          </div>
        )}

        {/* 瀑布图 */}
        <Card>
          <CardHeader className="py-3 px-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <CardTitle className="text-sm font-medium text-slate-700">
                执行时序
              </CardTitle>
              <span className="text-xs text-slate-500">
              窗口 {formatDuration(timeline.totalWindowMs)}
            </span>
            </div>
          </CardHeader>
          <CardContent className="overflow-x-auto p-0">
            {timeline.nodes.length === 0 ? (
                <div className="py-16 text-center text-slate-400">
                  <Activity className="h-10 w-10 mx-auto mb-3 opacity-50" />
                  <p>暂无节点记录</p>
                </div>
            ) : (
                <div className="min-w-[720px]">
                  <div className="grid grid-cols-[minmax(180px,1fr)_120px_2fr_100px] gap-4 px-4 py-2 text-xs font-medium text-slate-500 bg-slate-50 border-y border-slate-100">
                    <span>节点</span>
                    <span>类型</span>
                    <span>时间线</span>
                    <span className="text-right">耗时</span>
                  </div>

                  <div className="grid grid-cols-[minmax(180px,1fr)_120px_2fr_100px] gap-4 px-4 bg-white">
                    <div />
                    <div />
                    <TimeScale totalMs={timeline.totalWindowMs} />
                    <div />
                  </div>

                  <div className="divide-y divide-slate-50">
                    {timeline.nodes.map((node) => {
                      const nodeDisplayName = prettifyNodeName(node.nodeName || node.methodName || node.nodeId);
                      const nodeStatus = normalizeStatus(node.status);
                      const isTopSlowest = node.nodeId === stats.slowStages[0]?.nodeId;
                      const isSelected = node.nodeId === activeNodeId;
                      const isRoot = isTraceRoot(node);

                      return (
                          <WaterfallRow
                              key={node.nodeId}
                              node={node}
                              nodeDisplayName={nodeDisplayName}
                              nodeStatus={nodeStatus}
                              isTopSlowest={isTopSlowest && !isRoot}
                              isSelected={isSelected}
                              isRoot={isRoot}
                              onSelect={isRoot ? undefined : () => selectNode(node.nodeId)}
                          />
                      );
                    })}
                  </div>
                </div>
            )}
          </CardContent>
        </Card>

      </div>
  );
}
