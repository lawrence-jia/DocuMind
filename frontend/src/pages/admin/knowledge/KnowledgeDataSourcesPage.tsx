import { useCallback, useEffect, useState, type FormEvent } from "react";
import { ArrowLeft, History, Link2, Plus, RefreshCw, Rss } from "lucide-react";
import { Link, useParams } from "react-router-dom";
import { toast } from "sonner";

import { EmptyState } from "@/components/common/EmptyState";
import { ResourceError } from "@/components/common/ResourceError";
import {
  AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent,
  AlertDialogDescription, AlertDialogFooter, AlertDialogHeader, AlertDialogTitle
} from "@/components/ui/alert-dialog";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Textarea } from "@/components/ui/textarea";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import {
  createDataSource, deleteDataSource, listDataSourceRuns, listDataSources, syncDataSource, updateDataSource,
  type DataSourceSettings, type KnowledgeDataSource, type SyncRun, type SyncStatus
} from "@/services/knowledgeDataSourceService";
import { getKnowledgeBase } from "@/services/knowledgeService";
import { getErrorMessage } from "@/utils/error";
import { formatFullDateTime } from "@/utils/time";

const frequencyLabels: Record<number, string> = {
  0: "仅手动同步",
  15: "每 15 分钟",
  60: "每小时",
  360: "每 6 小时",
  1440: "每天"
};
const statusLabels: Record<SyncStatus, string> = {
  queued: "排队中", running: "同步中", success: "同步完成", partial: "部分失败", failed: "同步失败"
};
const kindLabels = { urls: "网址列表", feed: "RSS / Atom" };
const active = (run?: SyncRun) => run?.status === "queued" || run?.status === "running";
const initial: DataSourceSettings = { name: "", kind: "urls", addresses: "", intervalMinutes: 0, paused: false };
const selectClass = "flex h-10 w-full rounded-md border border-input bg-background px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring";

export function KnowledgeDataSourcesPage() {
  const { kbId } = useParams();
  return kbId ? <DataSources key={kbId} kbId={kbId} /> : null;
}

function DataSources({ kbId }: { kbId: string }) {
  const [name, setName] = useState("");
  const [sources, setSources] = useState<KnowledgeDataSource[] | null>(null);
  const [error, setError] = useState("");
  const [editor, setEditor] = useState<{ id?: string; settings: DataSourceSettings } | null>(null);
  const [historyId, setHistoryId] = useState<string | null>(null);
  const [deleting, setDeleting] = useState<KnowledgeDataSource | null>(null);
  const [busy, setBusy] = useState(false);
  const request = useResourceRequest();

  const refresh = useCallback(async () => {
    const ticket = request.begin();
    try {
      const values = await listDataSources(kbId);
      if (request.current(ticket)) {
        setSources(values);
        setError("");
      }
    } catch (failure) {
      if (request.current(ticket)) setError(getErrorMessage(failure, "加载数据源失败"));
    }
  }, [kbId, request]);

  useEffect(() => {
    let mounted = true;
    void getKnowledgeBase(kbId).then((kb) => { if (mounted) setName(kb.name); }).catch(() => {});
    return () => { mounted = false; };
  }, [kbId]);

  useEffect(() => { void refresh(); }, [refresh]);
  const polling = sources?.some((source) => active(source.latestRun) || (!source.paused && source.intervalMinutes > 0));
  useEffect(() => {
    if (!polling) return;
    const timer = window.setInterval(() => void refresh(), 5000);
    return () => window.clearInterval(timer);
  }, [polling, refresh]);

  const mutate = async (operation: () => Promise<unknown>, message: string, onSuccess?: () => void) => {
    setBusy(true);
    try {
      await operation();
      onSuccess?.();
      toast.success(message);
      await refresh();
    } catch (failure) {
      toast.error(getErrorMessage(failure, "操作失败，请重试"));
    } finally {
      setBusy(false);
    }
  };

  const save = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!editor) return;
    const { id, settings } = editor;
    void mutate(() => id ? updateDataSource(kbId, id, settings) : createDataSource(kbId, settings),
      id ? "已保存数据源" : "已添加数据源并提交首次同步", () => setEditor(null));
  };

  const setField = <K extends keyof DataSourceSettings>(key: K, value: DataSourceSettings[K]) =>
    setEditor((current) => current && { ...current, settings: { ...current.settings, [key]: value } });
  const history = sources?.find((source) => source.id === historyId);
  const add = () => setEditor({ settings: initial });

  return (
    <section className="admin-page">
      <div className="admin-page-header">
        <div>
          <h1 className="admin-page-title">数据源</h1>
          <p className="admin-page-subtitle">{name || "知识库"} · 从网址或订阅源持续更新文档</p>
        </div>
        <div className="admin-page-actions">
          <Button variant="outline" asChild>
            <Link to={`/admin/knowledge/${kbId}`}><ArrowLeft className="mr-2 h-4 w-4" />文档管理</Link>
          </Button>
          {sources && sources.length > 0 ? <Button onClick={add}><Plus className="mr-2 h-4 w-4" />添加数据源</Button> : null}
        </div>
      </div>

      <ResourceError message={error} stale={sources !== null} onRetry={() => void refresh()} />
      {!sources && !error ? <p className="text-sm text-muted-foreground">正在加载数据源…</p> : null}
      {sources && sources.length === 0 ? (
        <div className="rounded-xl border border-dashed bg-card py-10">
          <EmptyState title="还没有数据源" description="添加一组网址或一个 RSS / Atom 订阅，让文档随来源更新。" />
          <div className="flex justify-center"><Button onClick={add}><Plus className="mr-2 h-4 w-4" />添加数据源</Button></div>
        </div>
      ) : null}
      {sources && sources.length > 0 ? (
        <ul className="divide-y rounded-xl border bg-card">
          {sources.map((source) => {
            const latest = source.latestRun;
            const Icon = source.kind === "feed" ? Rss : Link2;
            const locked = busy || active(latest);
            return (
              <li key={source.id} className="grid gap-4 p-5 xl:grid-cols-[minmax(0,1fr)_minmax(0,260px)_auto] xl:items-center">
                <div className="flex min-w-0 items-start gap-4">
                  <span className="rounded-lg bg-muted p-2.5 text-brand-700"><Icon aria-hidden="true" className="h-5 w-5" /></span>
                  <div className="min-w-0">
                    <h2 className="break-words font-semibold">{source.name}</h2>
                    <p className="mt-1 text-sm text-muted-foreground">
                      {kindLabels[source.kind]} · {source.paused ? "已暂停定时同步" : frequencyLabels[source.intervalMinutes]}
                    </p>
                    <p className="mt-1 truncate text-xs text-muted-foreground" title={source.addresses}>
                      {source.kind === "urls" ? `${source.addresses.split("\n").length} 个网址` : source.addresses}
                    </p>
                  </div>
                </div>
                <div>
                  {latest ? <RunSummary run={latest} /> : <p className="text-sm text-muted-foreground">暂无同步记录</p>}
                  {source.nextSyncAt && !active(latest) ? <p className="mt-1 text-xs text-muted-foreground">下次同步 {formatFullDateTime(source.nextSyncAt)}</p> : null}
                </div>
                <div className="flex flex-wrap gap-2">
                  <Button variant="outline" size="sm" disabled={locked}
                    onClick={() => void mutate(() => syncDataSource(kbId, source.id), "已提交同步")}>
                    <RefreshCw className="mr-2 h-4 w-4" />立即同步
                  </Button>
                  <Button variant="ghost" size="sm" onClick={() => setHistoryId(source.id)}>
                    <History className="mr-2 h-4 w-4" />同步记录
                  </Button>
                  <Button variant="ghost" size="sm" disabled={locked} onClick={() => setEditor({ id: source.id, settings: source })}>编辑</Button>
                  <Button variant="ghost" size="sm" disabled={locked} onClick={() => setDeleting(source)}>移除</Button>
                </div>
              </li>
            );
          })}
        </ul>
      ) : null}

      <Dialog open={editor !== null} onOpenChange={(open) => { if (!open && !busy) setEditor(null); }}>
        {editor ? (
          <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-lg">
            <DialogHeader>
              <DialogTitle>{editor.id ? "编辑数据源" : "添加数据源"}</DialogTitle>
              <DialogDescription>{editor.id ? "修改将在下一次同步时生效。" : "保存后自动提交首次同步。"}</DialogDescription>
            </DialogHeader>
            <form onSubmit={save} className="space-y-4">
              <div className="space-y-2">
                <Label htmlFor="source-name">名称</Label>
                <Input id="source-name" value={editor.settings.name} onChange={(e) => setField("name", e.target.value)} required maxLength={100} />
              </div>
              <div className="space-y-2">
                <Label htmlFor="source-kind">类型</Label>
                <select id="source-kind" className={selectClass} value={editor.settings.kind}
                  onChange={(e) => setField("kind", e.target.value === "feed" ? "feed" : "urls")}>
                  <option value="urls">网址列表</option><option value="feed">RSS / Atom</option>
                </select>
              </div>
              <div className="space-y-2">
                <Label htmlFor="source-addresses">{editor.settings.kind === "feed" ? "订阅地址" : "网址"}</Label>
                <Textarea id="source-addresses" value={editor.settings.addresses} rows={editor.settings.kind === "feed" ? 2 : 4}
                  onChange={(e) => setField("addresses", e.target.value)} required maxLength={52000}
                  placeholder={editor.settings.kind === "feed" ? "https://example.org/feed.xml" : "https://example.org/guide.pdf"} />
                <p className="text-xs text-muted-foreground">
                  {editor.settings.kind === "feed" ? "同步订阅源中的文章链接，每次最多 50 篇。" : "每行一个公开文档或网页地址，最多 50 个。"}
                </p>
              </div>
              <div className="space-y-2">
                <Label htmlFor="source-frequency">同步频率</Label>
                <select id="source-frequency" className={selectClass} value={editor.settings.intervalMinutes}
                  onChange={(e) => setField("intervalMinutes", Number(e.target.value))}>
                  {[0, 15, 60, 360, 1440].map((minutes) => <option key={minutes} value={minutes}>{frequencyLabels[minutes]}</option>)}
                </select>
              </div>
              {editor.settings.intervalMinutes > 0 ? (
                <label className="flex items-center gap-2 text-sm">
                  <input type="checkbox" checked={editor.settings.paused} onChange={(e) => setField("paused", e.target.checked)} />
                  暂停定时同步
                </label>
              ) : null}
              <DialogFooter>
                <Button type="button" variant="outline" onClick={() => setEditor(null)} disabled={busy}>取消</Button>
                <Button type="submit" disabled={busy}>{editor.id ? "保存" : "保存并同步"}</Button>
              </DialogFooter>
            </form>
          </DialogContent>
        ) : null}
      </Dialog>

      {history ? <SyncHistory key={history.id} kbId={kbId} source={history} close={() => setHistoryId(null)} /> : null}

      <AlertDialog open={deleting !== null} onOpenChange={(open) => { if (!open && !busy) setDeleting(null); }}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>移除「{deleting?.name}」？</AlertDialogTitle>
            <AlertDialogDescription>同步会停止，同步记录会删除。已入库的文档留在知识库中。</AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={busy}>取消</AlertDialogCancel>
            <AlertDialogAction disabled={busy} onClick={(event) => {
              event.preventDefault();
              if (deleting) void mutate(() => deleteDataSource(kbId, deleting.id), "已移除数据源", () => setDeleting(null));
            }}>移除数据源</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </section>
  );
}

function RunSummary({ run }: { run: SyncRun }) {
  return (
    <div className="space-y-1">
      <Badge variant={run.status === "failed" ? "destructive" : active(run) ? "secondary" : "outline"}>
        {statusLabels[run.status]}
      </Badge>
      {!active(run) ? (
        <p className="text-xs tabular-nums text-muted-foreground">
          新增 {run.imported} · 更新 {run.updated} · 跳过 {run.skipped} · 失败 {run.failed}
        </p>
      ) : null}
    </div>
  );
}

function SyncHistory({ kbId, source, close }: { kbId: string; source: KnowledgeDataSource; close: () => void }) {
  const [runs, setRuns] = useState<SyncRun[] | null>(null);
  const [error, setError] = useState("");
  const request = useResourceRequest();
  const load = useCallback(async () => {
    const ticket = request.begin();
    try {
      const values = await listDataSourceRuns(kbId, source.id);
      if (request.current(ticket)) { setRuns(values); setError(""); }
    } catch (failure) {
      if (request.current(ticket)) setError(getErrorMessage(failure, "加载同步记录失败"));
    }
  }, [kbId, source.id, request]);

  useEffect(() => { void load(); }, [load, source.latestRun?.id, source.latestRun?.status]);
  return (
    <Dialog open onOpenChange={(open) => { if (!open) close(); }}>
      <DialogContent className="max-h-[85dvh] overflow-y-auto sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>{source.name} · 同步记录</DialogTitle>
          <DialogDescription>最近 20 次运行。新增数按已提交的入库任务计，解析进度可在文档管理查看。</DialogDescription>
        </DialogHeader>
        <ResourceError message={error} onRetry={() => void load()} />
        {!runs && !error ? <p className="text-sm text-muted-foreground">正在加载同步记录…</p> : null}
        {runs?.length === 0 ? <p className="text-sm text-muted-foreground">暂无同步记录。</p> : null}
        <ol className="divide-y">
          {runs?.map((run) => (
            <li key={run.id} className="space-y-2 py-3">
              <p className="text-sm font-medium">{formatFullDateTime(run.startedAt || run.createTime)} · {run.trigger === "schedule" ? "定时同步" : "手动同步"}</p>
              <RunSummary run={run} />
              {run.message ? <p className="whitespace-pre-line break-words text-sm text-destructive">{run.message}</p> : null}
            </li>
          ))}
        </ol>
      </DialogContent>
    </Dialog>
  );
}
