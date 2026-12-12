import type { PageResult } from "@/types/pagination";
import { useCallback, useEffect, useState } from "react";
import { api } from "@/services/api";
import { ResourceError } from "@/components/common/ResourceError";
import { Button } from "@/components/ui/button";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import { getDocumentProcessingTasks, startDocumentChunk, type DocumentProcessingTask } from "@/services/knowledgeService";
import { getErrorMessage } from "@/utils/error";

type Stage = {
  stage: string;
  status: string;
  details?: { processed?: number; chunks?: number; total?: number; engine?: string };
  error_message?: string;
};
type TaskCount = { status: string; count: number };
type State = {
  status: string;
  stage: string;
  version: number;
  pending: number;
  summary?: string;
  errorMessage?: string;
  tags: Array<{ id: string; name: string }>;
  stages: Stage[];
  tasks: Array<TaskCount & { kind: string; error_message?: string }>;
  images: TaskCount[];
  imageErrors: string[];
  imageWarnings: number;
};

const pipeline = [
  "queued",
  "extract",
  "chunk",
  "preprocess",
  "chunking",
  "embedding",
  "multimodal",
  "postprocess"
];
const labels: Record<string, string> = {
  queued: "等待执行",
  extract: "文档提取",
  chunk: "文档切块",
  preprocess: "正文清洗",
  chunking: "切片落库",
  embedding: "建索引",
  multimodal: "图片理解",
  postprocess: "知识增强",
  completed: "已完成",
  finalizing: "增强处理中",
  running: "处理中",
  cancelled: "已取消",
  failed: "失败",
  success: "已完成",
  pending: "等待中",
  done: "完成",
  skipped: "跳过",
  summary: "摘要画像",
  question: "问题生成",
  autotag: "自动标签",
  image: "图片理解",
  graph: "历史图谱任务",
  wiki: "历史 Wiki 任务"
};
const isActive = (status?: string) => status === "running" || status === "finalizing";
const label = (key: string) => labels[key] ?? key;

function ProcessingTasks({ docId, version }: { docId: string; version: number }) {
  const [page, setPage] = useState<PageResult<DocumentProcessingTask> | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<{ current: number; message: string } | null>(null);
  const request = useResourceRequest();
  const load = useCallback(async (current: number) => {
    const ticket = request.begin();
    setLoading(true);
    setError(null);
    try {
      const result = await getDocumentProcessingTasks(docId, version, current);
      if (request.current(ticket)) setPage(result);
    } catch (e) {
      if (request.current(ticket)) setError({ current, message: getErrorMessage(e, "无法加载子任务") });
    } finally {
      if (request.current(ticket)) setLoading(false);
    }
  }, [docId, version, request]);
  useEffect(() => { void load(1); }, [load]);

  return <div id="document-processing-tasks" className="space-y-3 rounded-md border p-3" aria-busy={loading}>
    {error && <ResourceError message={error.message} stale={Boolean(page)} onRetry={() => void load(error.current)} />}
    {loading && !page && <p role="status" className="text-muted-foreground">正在读取子任务…</p>}
    {page?.total === 0 && <p className="text-muted-foreground">本轮暂无子任务。</p>}
    {page && page.records.length > 0 && (
      <ul className="divide-y">
        {page.records.map((task) => (
          <li key={`${task.kind}-${task.id}`} className="space-y-1 py-2">
            <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
              <strong>{label(task.kind)}</strong>
              <span className={task.status === "failed" ? "text-destructive" : "text-muted-foreground"}>{label(task.status)}</span>
              <span className="text-muted-foreground">重试 {Math.max(0, task.attempts - 1)} 次</span>
              <span className="break-all font-mono text-xs text-muted-foreground">{task.id}</span>
            </div>
            {task.errorMessage && <p className="break-words text-destructive">{task.errorMessage}</p>}
          </li>
        ))}
      </ul>
    )}
    {page && (
      <div className="flex flex-wrap items-center justify-end gap-2 text-muted-foreground">
        <Button variant="outline" size="sm" disabled={loading} onClick={() => void load(page.current)}>刷新明细</Button>
        {page.pages > 1 && <>
          <Button variant="outline" size="sm" disabled={loading || page.current <= 1} onClick={() => void load(page.current - 1)}>上一页</Button>
          <span>{page.current} / {page.pages}</span>
          <Button variant="outline" size="sm" disabled={loading || page.current >= page.pages} onClick={() => void load(page.current + 1)}>下一页</Button>
        </>}
      </div>
    )}
  </div>;
}

export function DocumentProcessingPanel({
  docId,
  onStatusChange
}: {
  docId: string;
  onStatusChange: () => void;
}) {
  const [state, setState] = useState<State | null>(null);
  const [error, setError] = useState("");
  const [actionError, setActionError] = useState("");
  const [busy, setBusy] = useState(false);
  const [revision, setRevision] = useState(0);
  const [tasksOpen, setTasksOpen] = useState(false);

  useEffect(() => {
    if (busy) return;
    const abort = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    const load = async () => {
      try {
        const data = await api.get<unknown, State>(`/knowledge-base/docs/${docId}/processing`, {
          signal: abort.signal
        });
        if (abort.signal.aborted) return;
        setState(data);
        setError("");
        if (isActive(data.status)) timer = setTimeout(() => void load(), 2000);
      } catch (e) {
        if (abort.signal.aborted) return;
        setError(getErrorMessage(e, "加载处理状态失败"));
      }
    };
    void load();
    return () => {
      abort.abort();
      clearTimeout(timer);
    };
  }, [docId, busy, revision]);

  const act = async (cancel: boolean) => {
    if (!state) return;
    setBusy(true);
    setActionError("");
    try {
      if (cancel) {
        await api.post(`/knowledge-base/docs/${docId}/cancel-processing`, undefined, {
          params: { version: state.version }
        });
      } else {
        await startDocumentChunk(docId);
      }
      onStatusChange();
    } catch (e) {
      setActionError(getErrorMessage(e, cancel ? "取消失败" : "重新入库失败"));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="space-y-4 text-sm" aria-label="文档处理进度">
      {error && (
        <div className="flex items-center gap-3" role="alert">
          <p className="text-destructive">{error}</p>
          <Button size="sm" variant="outline" onClick={() => setRevision((n) => n + 1)}>
            刷新
          </Button>
        </div>
      )}
      {actionError && (
        <p role="alert" className="text-destructive">
          {actionError}
        </p>
      )}
      {!state && !error && (
        <p role="status" className="text-muted-foreground">
          正在读取入库进度…
        </p>
      )}
      {state && (
        <>
          <div className="flex items-center justify-between gap-3">
            <p role="status">
              <strong>{label(state.status)}</strong>
              {state.version > 0 && (
                <span className="ml-2 text-muted-foreground">第 {state.version} 次处理</span>
              )}
              {state.status === "finalizing" && <span> · 剩余 {state.pending} 个增强任务</span>}
            </p>
            {isActive(state.status) && (
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void act(true)}>
                取消处理
              </Button>
            )}
            {["failed", "cancelled"].includes(state.status) && (
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void act(false)}>
                重新入库
              </Button>
            )}
          </div>
          {state.errorMessage && (
            <p className={state.status === "failed" ? "text-destructive" : "text-muted-foreground"}>
              {state.errorMessage}
            </p>
          )}
          <ol className="divide-y rounded-md border px-3">
            {pipeline
              .filter((key) => key !== "queued" || state.stage === key)
              .map((key) => {
                const stage = state.stages.find((row) => row.stage === key);
                const status =
                  stage?.status ?? (isActive(state.status) && state.stage === key ? "running" : "");
                const details = stage?.details;
                return (
                  <li key={key} className="py-2">
                    <div className="flex justify-between gap-3">
                      <span>{label(key)}</span>
                      <span
                        className={
                          status === "failed" ? "text-destructive" : "text-muted-foreground"
                        }
                      >
                        {details?.processed != null && details.total != null && (
                          <span className="mr-2 tabular-nums">
                            {details.processed}/{details.total}
                          </span>
                        )}
                        {status ? label(status) : "—"}
                      </span>
                    </div>
                    {stage?.error_message && stage.error_message !== state.errorMessage && (
                      <p className="text-destructive">{stage.error_message}</p>
                    )}
                  </li>
                );
              })}
          </ol>
          {state.images?.length > 0 && (
            <div className="space-y-1">
              <p>
                图片任务 ·{" "}
                {state.images.map(({ status, count }) => `${label(status)} ${count}`).join(" · ")}
              </p>
              {state.imageWarnings > 0 && (
                <p className="text-muted-foreground">
                  {state.imageWarnings} 张图片的 OCR 或描述未完全生成。
                </p>
              )}
              {state.imageErrors?.map((message) => (
                <p key={message} className="text-destructive">
                  {message}
                </p>
              ))}
            </div>
          )}
          {state.tasks.length > 0 && (
            <ul className="space-y-1">
              {state.tasks.map((task) => (
                <li key={`${task.kind}-${task.status}`}>
                  {label(task.kind)} · {label(task.status)} {task.count}
                  {task.error_message && <p className="text-destructive">{task.error_message}</p>}
                </li>
              ))}
            </ul>
          )}
          {state.version > 0 && (state.images.length > 0 || state.tasks.length > 0) && (
            <div className="space-y-3">
              <Button variant="outline" size="sm" aria-expanded={tasksOpen} aria-controls={tasksOpen ? "document-processing-tasks" : undefined} onClick={() => setTasksOpen((open) => !open)}>
                {tasksOpen ? "收起子任务" : "查看子任务"}
              </Button>
              {tasksOpen && <ProcessingTasks key={state.version} docId={docId} version={state.version} />}
            </div>
          )}
          {state.summary && <p>{state.summary}</p>}
          {state.tags.length > 0 && <p>标签 · {state.tags.map((tag) => tag.name).join("、")}</p>}
        </>
      )}
    </section>
  );
}
