import { useEffect, useState } from "react";
import { api } from "@/services/api";
import { Button } from "@/components/ui/button";
import { startDocumentChunk } from "@/services/knowledgeService";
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
  graph: "图谱",
  autotag: "自动标签",
  wiki: "Wiki"
};
const isActive = (status?: string) => status === "running" || status === "finalizing";
const label = (key: string) => labels[key] ?? key;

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
          {state.summary && <p>{state.summary}</p>}
          {state.tags.length > 0 && <p>标签 · {state.tags.map((tag) => tag.name).join("、")}</p>}
        </>
      )}
    </section>
  );
}
