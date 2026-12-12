import type { PageResult } from "@/types/pagination";
import { useCallback, useEffect, useState } from "react";

import { ResourceError } from "@/components/common/ResourceError";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import { getDocumentScheduleExecutions, type DocumentScheduleExecution } from "@/services/knowledgeService";
import { getErrorMessage } from "@/utils/error";
import { formatFullDateTime } from "@/utils/time";

const statusLabels: Record<string, string> = {
  running: "刷新中", success: "成功", failed: "失败", skipped: "已跳过"
};

export function DocumentScheduleDialog({ docId, docName, onClose }: { docId: string; docName: string; onClose: () => void }) {
  const [page, setPage] = useState<PageResult<DocumentScheduleExecution> | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<{ current: number; message: string } | null>(null);
  const request = useResourceRequest();

  const load = useCallback(async (current: number) => {
    const ticket = request.begin();
    setLoading(true);
    setError(null);
    try {
      const data = await getDocumentScheduleExecutions(docId, current);
      if (request.current(ticket)) setPage(data);
    } catch (failure) {
      if (request.current(ticket)) setError({ current, message: getErrorMessage(failure, "加载 URL 刷新记录失败") });
    } finally {
      if (request.current(ticket)) setLoading(false);
    }
  }, [docId, request]);

  useEffect(() => { void load(1); }, [load]);

  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="max-h-[85vh] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>URL 刷新记录</DialogTitle>
          <DialogDescription>{docName}</DialogDescription>
        </DialogHeader>
        {error && <ResourceError message={error.message} stale={Boolean(page)} onRetry={() => void load(error.current)} />}
        {!page && loading && <p role="status" className="text-sm text-muted-foreground">正在加载…</p>}
        {page?.records.length === 0 && <p className="text-sm text-muted-foreground">暂无 URL 刷新记录</p>}
        {page && page.records.length > 0 && (
          <ul className="divide-y rounded-lg border">
            {page.records.map((run) => (
              <li key={run.id} className="space-y-2 px-4 py-3 text-sm">
                <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
                  <Badge variant={run.status === "failed" ? "destructive" : "secondary"}>{statusLabels[run.status] ?? run.status}</Badge>
                  {run.startTime && <span className="text-muted-foreground">开始 {formatFullDateTime(run.startTime)}</span>}
                  {run.endTime && <span className="text-muted-foreground">结束 {formatFullDateTime(run.endTime)}</span>}
                </div>
                {run.message && <p className="break-words">{run.message}</p>}
              </li>
            ))}
          </ul>
        )}
        {page && page.pages > 1 && (
          <div className="flex items-center justify-end gap-2 text-sm text-muted-foreground">
            <Button variant="outline" size="sm" disabled={loading || page.current <= 1} onClick={() => void load(page.current - 1)}>上一页</Button>
            <span>{page.current} / {page.pages}</span>
            <Button variant="outline" size="sm" disabled={loading || page.current >= page.pages} onClick={() => void load(page.current + 1)}>下一页</Button>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
