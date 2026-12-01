import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import { Database, FileUp, LockKeyhole, RefreshCw, Server, SlidersHorizontal } from "lucide-react";
import { toast } from "sonner";

import { SystemRuntimePanel } from "./SystemRuntimePanel";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { ResourceError } from "@/components/common/ResourceError";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import type { ChatModelCandidate, IndexStorageQuota, ModelCandidate, SystemSettings } from "@/services/settingsService";
import { getIndexStorageQuota, getSystemSettings, updateIndexStorageQuota } from "@/services/settingsService";
import { getErrorMessage } from "@/utils/error";

function display(value: string | number | null | undefined): string {
  return value === null || value === undefined || value === "" ? "未配置" : String(value);
}

function fileSize(bytes: number): string {
  if (bytes < 0) return "不限制";
  if (bytes >= 1024 * 1024) return `${Number((bytes / (1024 * 1024)).toFixed(2))} MB`;
  if (bytes >= 1024) return `${Number((bytes / 1024).toFixed(2))} KB`;
  return `${bytes} B`;
}

function Enabled({ value }: { value: boolean | null | undefined }) {
  const active = value === true;
  return <span className={active ? "text-[var(--accent-primary)]" : "text-muted-foreground"}>{active ? "已启用" : value === false ? "已停用" : "未配置"}</span>;
}

function Setting({ label, value, note }: { label: string; value: ReactNode; note?: string }) {
  return (
    <div className="min-w-0 py-3">
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="mt-1.5 break-words text-sm font-medium text-foreground">{value}</dd>
      {note ? <dd className="mt-1 text-xs leading-5 text-muted-foreground">{note}</dd> : null}
    </div>
  );
}

function Section({ icon, title, description, children }: { icon: ReactNode; title: string; description: string; children: ReactNode }) {
  return (
    <section className="overflow-hidden rounded-xl border border-border bg-card">
      <div className="flex items-start gap-3 border-b border-border/70 px-5 py-4 sm:px-6">
        <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-accent text-[var(--accent-primary)]" aria-hidden="true">{icon}</span>
        <div className="min-w-0">
          <h2 className="text-base font-semibold text-foreground">{title}</h2>
          <p className="mt-1 text-xs leading-5 text-muted-foreground">{description}</p>
        </div>
      </div>
      <div className="px-5 py-2 sm:px-6">{children}</div>
    </section>
  );
}

function ModelHeader({ title, id, defaultId, enabled }: { title: string; id: string; defaultId: string | null; enabled: boolean | null | undefined }) {
  return (
    <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
      <h3 className="break-all text-sm font-semibold text-foreground">{title || "未命名模型"}</h3>
      {id && id === defaultId ? <span className="text-xs font-medium text-[var(--accent-primary)]">默认模型</span> : null}
      <span className="text-xs"><Enabled value={enabled} /></span>
    </div>
  );
}

function ChatModel({ candidate, defaultId }: { candidate: ChatModelCandidate; defaultId: string | null }) {
  return (
    <div className="py-4">
      <ModelHeader title={candidate.id} id={candidate.id} defaultId={defaultId} enabled={candidate.enabled} />
      <dl className="mt-1 grid gap-x-6 sm:grid-cols-2 xl:grid-cols-4">
        <Setting label="模型名称" value={display(candidate.model)} />
        <Setting label="接入协议" value={display(candidate.protocol)} />
        <Setting label="服务主机" value={display(candidate.serviceOrigin)} />
        <Setting label="API Key" value={candidate.apiKeyConfigured ? "已配置" : "未配置"} />
      </dl>
    </div>
  );
}

function EmbeddingModel({ candidate, defaultId }: { candidate: ModelCandidate; defaultId: string | null }) {
  return (
    <div className="py-4">
      <ModelHeader title={candidate.id} id={candidate.id} defaultId={defaultId} enabled={candidate.enabled} />
      <dl className="mt-1 grid gap-x-6 sm:grid-cols-2 xl:grid-cols-4">
        <Setting label="模型名称" value={display(candidate.model)} />
        <Setting label="提供方" value={display(candidate.provider)} />
        <Setting label="服务主机" value={display(candidate.serviceOrigin)} />
        <Setting label="向量维度" value={display(candidate.dimension)} />
      </dl>
    </div>
  );
}

function IndexStorageSettings() {
  const [usage, setUsage] = useState<IndexStorageQuota | null>(null);
  const [limit, setLimit] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const request = useResourceRequest();
  const load = useCallback(async () => {
    const ticket = request.begin();
    setError("");
    try {
      const data = await getIndexStorageQuota();
      if (request.current(ticket)) {
        setUsage(data);
        setLimit(String(data.quotaBytes));
      }
    } catch (failure) {
      if (request.current(ticket)) setError(getErrorMessage(failure, "无法读取索引配额"));
    }
  }, [request]);
  useEffect(() => { void load(); }, [load]);

  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const quotaBytes = Number(limit);
    if (!limit.trim() || !Number.isSafeInteger(quotaBytes) || quotaBytes < 0) {
      toast.error("请输入非负整数");
      return;
    }
    setSaving(true);
    try {
      const data = await updateIndexStorageQuota(quotaBytes);
      setUsage(data);
      setLimit(String(data.quotaBytes));
      toast.success("索引配额已保存");
    } catch (failure) {
      toast.error(getErrorMessage(failure, "无法保存索引配额"));
    } finally {
      setSaving(false);
    }
  };

  return (
    <Section icon={<Database className="h-[18px] w-[18px]" />} title="索引存储"
      description="控制知识库分块和索引可使用的空间。">
      <ResourceError message={error} stale={Boolean(usage)} onRetry={() => void load()} />
      {usage ? (
        <>
          <dl className="grid gap-x-8 sm:grid-cols-3">
            <Setting label="当前配额" value={usage.quotaBytes === 0 ? "不限制" : fileSize(usage.quotaBytes)} />
            <Setting label="已占用" value={fileSize(usage.usedBytes)} />
            <Setting label="任务预留" value={fileSize(usage.reservedBytes)} />
          </dl>
          <form onSubmit={(event) => void save(event)} className="flex flex-wrap items-end gap-3 border-t py-4">
            <label className="grid gap-1.5 text-sm">
              配额（字节）
              <Input type="number" min={0} step={1} required value={limit}
                onChange={(event) => setLimit(event.target.value)} disabled={saving} />
            </label>
            <Button type="submit" disabled={saving || !limit.trim() || Number(limit) === usage.quotaBytes}>
              {saving ? "保存中…" : "保存配额"}
            </Button>
            <p className="basis-full text-xs text-muted-foreground">填 0 表示不设上限。保存后立即生效。</p>
          </form>
        </>
      ) : !error ? <p className="py-3 text-sm text-muted-foreground" role="status">正在读取索引配额…</p> : null}
    </Section>
  );
}

export function SystemSettingsPage() {
  const [settings, setSettings] = useState<SystemSettings | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const sequence = useRef(0);

  const loadSettings = useCallback(async () => {
    const current = ++sequence.current;
    setLoading(true);
    setError("");
    try {
      const data = await getSystemSettings();
      if (current === sequence.current) setSettings(data);
    } catch (failure) {
      if (current === sequence.current) {
        setSettings(null);
        setError(getErrorMessage(failure, "无法读取当前配置"));
      }
    } finally {
      if (current === sequence.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadSettings();
    return () => { sequence.current++; };
  }, [loadSettings]);

  return (
    <div className="admin-page max-w-[1280px]">
      <div className="admin-page-header">
        <div>
          <h1 className="admin-page-title">系统配置</h1>
          <p className="admin-page-subtitle">查看后端运行配置和依赖状态，管理索引存储配额。部署配置修改后需重启后端。</p>
        </div>
        <Button variant="outline" onClick={() => void loadSettings()} disabled={loading} className="self-start">
          <RefreshCw className={`mr-2 h-4 w-4 ${loading ? "animate-spin" : ""}`} aria-hidden="true" />刷新配置
        </Button>
      </div>

      <SystemRuntimePanel />
      <IndexStorageSettings />
      {loading && !settings ? <p className="text-sm text-muted-foreground" role="status">正在读取系统配置…</p> : null}
      {error ? (
        <div role="alert" className="rounded-xl border border-[#e8c5bf] bg-[var(--error-bg)] p-5">
          <p className="text-sm font-semibold text-[var(--error)]">配置读取失败</p>
          <p className="mt-1 text-sm text-muted-foreground">{error}</p>
          <Button variant="outline" className="mt-3" onClick={() => void loadSettings()} disabled={loading}>重试</Button>
        </div>
      ) : null}
      {settings ? (
        <>
          <div className="flex items-start gap-3 rounded-xl border border-border bg-accent px-4 py-3 text-sm text-[var(--accent-secondary)]">
            <LockKeyhole className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
            <p className="leading-6">API Key 只显示是否配置；服务地址仅显示主机。“已配置”不代表连接成功或密钥有效。</p>
          </div>

          <Section icon={<Server className="h-[18px] w-[18px]" />} title="模型与连接" description="以下是当前进程读取的模型候选项，不会在此页面发起连接测试。">
            <div className="py-3"><h3 className="text-xs font-medium text-muted-foreground">对话模型</h3>
              {settings.ai.chat.candidates.length ? (
                <div className="divide-y divide-border/70">{settings.ai.chat.candidates.map((candidate, index) => <ChatModel key={`${candidate.id}-${index}`} candidate={candidate} defaultId={settings.ai.chat.defaultModel} />)}</div>
              ) : <p className="py-4 text-sm text-muted-foreground">尚未配置对话模型。</p>}
              <p className="pb-1 text-xs text-muted-foreground">默认模型 ID：{display(settings.ai.chat.defaultModel)}</p>
            </div>
            <div className="border-t border-border/70 py-3"><h3 className="text-xs font-medium text-muted-foreground">Embedding 模型</h3>
              {settings.ai.embedding.candidates.length ? (
                <div className="divide-y divide-border/70">{settings.ai.embedding.candidates.map((candidate, index) => <EmbeddingModel key={`${candidate.id}-${index}`} candidate={candidate} defaultId={settings.ai.embedding.defaultModel} />)}</div>
              ) : <p className="py-4 text-sm text-muted-foreground">尚未配置 Embedding 模型。</p>}
              <p className="pb-1 text-xs text-muted-foreground">默认模型 ID：{display(settings.ai.embedding.defaultModel)}</p>
            </div>
          </Section>

          <Section icon={<SlidersHorizontal className="h-[18px] w-[18px]" />} title="检索与会话" description="实际生效的检索范围、对话上下文与任务上限。">
            <dl className="grid gap-x-8 sm:grid-cols-2 xl:grid-cols-4">
              <Setting label="向量维度" value={`${settings.rag.default.dimension} 维`} />
              <Setting label="检索候选数" value={`${settings.rag.retrieval.topK} 条`} />
              <Setting label="最大余弦距离" value={settings.rag.retrieval.maxDistance} note="距离越小，匹配越相近" />
              <Setting label="证据长度上限" value={`${settings.rag.retrieval.maxContextChars} 字符`} />
              <Setting label="问题改写" value={<Enabled value={settings.rag.queryRewrite.enabled} />} />
              <Setting label="最多检索问题数" value={`${settings.rag.queryRewrite.maxSearchQuestions} 个`} />
              <Setting label="最近对话轮数上限" value={`${settings.rag.memory.historyKeepTurns} 轮`} />
              <Setting label="历史摘要" value={<Enabled value={settings.rag.memory.summaryEnabled} />} />
              <Setting label="摘要触发阈值" value={`${settings.rag.memory.summaryStartTurns} 轮`} note="历史超出长度上限时也可能触发" />
              <Setting label="摘要最大长度" value={`${settings.rag.memory.summaryMaxChars} 字符`} />
              <Setting label="历史长度上限" value={`${settings.rag.memory.maxHistoryChars} 字符`} />
              <Setting label="输入大小上限" value={fileSize(settings.rag.retrieval.maxInputBytes)} note="按字节计，不是精确 Token 数" />
              <Setting label="最大输出 Token" value={settings.rag.retrieval.maxOutputTokens} />
              <Setting label="同时生成任务" value={`${settings.rag.execution.maxConcurrentTasks} 个`} />
              <Setting label="最多排队任务" value={`${settings.rag.execution.maxQueuedTasks} 个`} />
              <Setting label="任务超时" value={`${settings.rag.execution.taskTimeoutSeconds} 秒`} />
              <Setting label="回答长度上限" value={`${settings.rag.execution.maxAnswerChars} 字符`} />
            </dl>
          </Section>

          <Section icon={<FileUp className="h-[18px] w-[18px]" />} title="文档上传" description="当前后端接收文件的大小限制。">
            <dl className="grid gap-x-8 sm:grid-cols-2 xl:grid-cols-4">
              <Setting label="单个文件" value={fileSize(settings.upload.maxFileSize)} />
              <Setting label="单次请求" value={fileSize(settings.upload.maxRequestSize)} />
            </dl>
          </Section>
        </>
      ) : null}
    </div>
  );
}
