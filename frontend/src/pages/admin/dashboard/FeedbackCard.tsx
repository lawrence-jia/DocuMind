import { useCallback, useEffect, useState } from "react";

import { ResourceError } from "@/components/common/ResourceError";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import { getDashboardFeedback, type DashboardFeedback } from "@/services/dashboardService";
import { getErrorMessage } from "@/utils/error";
import { formatFullDateTime } from "@/utils/time";
import { formatNumber, formatPercent } from "./dashboardModel";

export function FeedbackCard({ revision }: { revision: number }) {
  const [data, setData] = useState<DashboardFeedback | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<{ current: number; message: string } | null>(null);
  const request = useResourceRequest();

  const load = useCallback(async (current: number) => {
    const ticket = request.begin();
    setLoading(true);
    setError(null);
    try {
      const feedback = await getDashboardFeedback(current);
      if (request.current(ticket)) setData(feedback);
    } catch (e) {
      if (request.current(ticket)) setError({ current, message: getErrorMessage(e, "无法加载回答反馈") });
    } finally {
      if (request.current(ticket)) setLoading(false);
    }
  }, [request]);

  useEffect(() => { void load(1); }, [load, revision]);
  const page = data?.page;
  const metrics = [
    ["点赞", formatNumber(data?.likes)],
    ["点踩", formatNumber(data?.dislikes)],
    ["好评率", formatPercent(data?.approvalRate)]
  ];

  return (
    <section className="dashboard-panel" aria-labelledby="answer-feedback-title">
      <Dialog onOpenChange={(open) => { if (open) void load(1); }}>
        <div className="dashboard-panel-heading">
          <div><h2 id="answer-feedback-title">回答反馈</h2><p>全部时间内的有效投票</p></div>
          <DialogTrigger asChild><Button variant="outline" size="sm">查看反馈</Button></DialogTrigger>
        </div>
        {error && <ResourceError message={error.message} stale={Boolean(data)} onRetry={() => void load(error.current)} />}
        <dl className="grid grid-cols-3 gap-3 px-4 pb-4 text-sm" aria-busy={loading}>
          {metrics.map(([label, value]) => (
            <div key={label}>
              <dt className="text-muted-foreground">{label}</dt>
              <dd className="mt-1 text-xl font-semibold tabular-nums">{value}</dd>
            </div>
          ))}
        </dl>
        <DialogContent className="max-w-2xl">
          <DialogHeader>
            <DialogTitle>回答反馈记录</DialogTitle>
            <DialogDescription>按最近投票时间排序</DialogDescription>
          </DialogHeader>
          {error && <ResourceError message={error.message} stale={Boolean(page)} onRetry={() => void load(error.current)} />}
          {loading && !page && <p role="status" className="text-sm text-muted-foreground">正在读取反馈…</p>}
          {page?.total === 0 && <p className="text-sm text-muted-foreground">暂无有效反馈。</p>}
          {page && page.records.length > 0 && (
            <Table>
              <TableHeader><TableRow><TableHead>最近投票时间</TableHead><TableHead>反馈</TableHead><TableHead>消息 ID</TableHead></TableRow></TableHeader>
              <TableBody>
                {page.records.map((row) => (
                  <TableRow key={row.id}>
                    <TableCell>{formatFullDateTime(row.votedAt)}</TableCell>
                    <TableCell>{row.vote === 1 ? "点赞" : "点踩"}</TableCell>
                    <TableCell className="break-all font-mono text-xs">{row.messageId}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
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
    </section>
  );
}
