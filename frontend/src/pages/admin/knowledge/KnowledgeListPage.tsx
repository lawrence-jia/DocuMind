import type { PageResult } from "@/types/pagination";
import { KnowledgeProcessingDialog } from "./KnowledgeProcessingDialog";
import { ResourceError } from "@/components/common/ResourceError";
import { useResourceRequest } from "@/hooks/useResourceRequest";
import { useDefaultPageSize } from "@/hooks/useDefaultPageSize";
import { EmptyState } from "@/components/common/EmptyState";
import { useCallback, useEffect, useRef, useState } from "react";
import { Database, FileBarChart, FolderOpen, Layers, Pencil, Plus, RefreshCw, Trash2 } from "lucide-react";
import { toast } from "sonner";
import { useNavigate, useSearchParams } from "react-router-dom";

import { Button } from "@/components/ui/button";
import { RelativeTime } from "@/components/RelativeTime";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from "@/components/ui/alert-dialog";
import { Badge } from "@/components/ui/badge";
import { Card, CardContent } from "@/components/ui/card";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";

import type { KnowledgeBase } from "@/services/knowledgeService";
import { deleteKnowledgeBase, getKnowledgeBasesPage, renameKnowledgeBase } from "@/services/knowledgeService";
import { CreateKnowledgeBaseDialog } from "@/components/admin/CreateKnowledgeBaseDialog";
import { getErrorMessage } from "@/utils/error";
import { cn } from "@/lib/utils";

const STATS_PAGE_SIZE = 200;

export function KnowledgeListPage() {
  const [processingBase,setProcessingBase]=useState<KnowledgeBase|null>(null);
  const [refreshRevision,setRefreshRevision]=useState(0);
  const [mutating,setMutating]=useState(false);
  const requests=useResourceRequest();
  const [resourceError,setResourceError]=useState("");
  const PAGE_SIZE = useDefaultPageSize();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const nameFromQuery = searchParams.get("name") || "";
  const [pageData, setPageData] = useState<PageResult<KnowledgeBase> | null>(null);
  const [loading, setLoading] = useState(true);
  const [deleteTarget, setDeleteTarget] = useState<KnowledgeBase | null>(null);
  const [createDialogOpen, setCreateDialogOpen] = useState(false);
  const [searchName, setSearchName] = useState(nameFromQuery);
  const [keyword, setKeyword] = useState(nameFromQuery);
  const [pageNo, setPageNo] = useState(1);
  useEffect(() => { setPageNo(1); }, [PAGE_SIZE]);
  const [renameDialog, setRenameDialog] = useState<{ open: boolean; kb: KnowledgeBase | null }>({
    open: false,
    kb: null
  });
  const [renameValue, setRenameValue] = useState("");
  const [stats, setStats] = useState({
    totalCount: 0,
    documentCount: 0,
    activeCount: 0,
    creatorCount: 0
  });
  const [statsLoading, setStatsLoading] = useState(true);
  const [statsError,setStatsError]=useState("");
  const statsRequestId = useRef(0);

  const knowledgeBases = pageData?.records || [];

  const loadKnowledgeBases = async (current = pageNo, name = keyword) => {
    const ticket=requests.begin();setResourceError("");
    try {
      setLoading(true);
      const data = await getKnowledgeBasesPage(current, PAGE_SIZE, name || undefined);
      if(!requests.current(ticket)) return;
      if(data.current>Math.max(1,data.pages)) {setPageNo(Math.max(1,data.pages));return;}
      setPageData(data);
    } catch (error) {
      if(!requests.current(ticket)) return;
      setResourceError(getErrorMessage(error,"加载知识库列表失败"));
    } finally {
      if(requests.current(ticket)) setLoading(false);
    }
  };

  const loadStats = useCallback(async (name = keyword) => {
    const requestId = ++statsRequestId.current;
    const normalized = name.trim();
    setStatsLoading(true);setStatsError("");
    try {
      const firstPage = await getKnowledgeBasesPage(1, STATS_PAGE_SIZE, normalized || undefined);
      if (statsRequestId.current !== requestId) return;

      let documentTotal = 0;
      let activeTotal = 0;
      const creatorNames = new Set<string>();
      const addRecords = (records: KnowledgeBase[] = []) => {
        records.forEach((kb) => {
          const docCount = kb.documentCount ?? 0;
          documentTotal += docCount;
          if (docCount > 0) {
            activeTotal += 1;
          }
          if (kb.createdBy) {
            creatorNames.add(kb.createdBy);
          }
        });
      };

      addRecords(firstPage.records || []);

      const totalCount = firstPage.total ?? (firstPage.records?.length || 0);
      const totalPages =
        firstPage.pages || Math.max(1, Math.ceil(totalCount / STATS_PAGE_SIZE));

      for (let page = 2; page <= totalPages; page += 1) {
        const nextPage = await getKnowledgeBasesPage(page, STATS_PAGE_SIZE, normalized || undefined);
        if (statsRequestId.current !== requestId) return;
        addRecords(nextPage.records || []);
      }

      if (statsRequestId.current !== requestId) return;
      setStats({
        totalCount,
        documentCount: documentTotal,
        activeCount: activeTotal,
        creatorCount: creatorNames.size
      });
    } catch (error) {
      if (statsRequestId.current !== requestId) return;
      console.error(error);
      setStatsError("知识库统计读取失败");
    } finally {
      if (statsRequestId.current === requestId) {
        setStatsLoading(false);
      }
    }
  }, [keyword]);

  useEffect(() => {
    loadKnowledgeBases();
  }, [pageNo, keyword, PAGE_SIZE, refreshRevision]);

  useEffect(() => {
    loadStats(keyword);
  }, [keyword, loadStats]);

  useEffect(() => {
    const trimmed = nameFromQuery.trim();
    if (trimmed !== keyword) {
      setSearchName(trimmed);
      setKeyword(trimmed);
      setPageNo(1);
    }
  }, [nameFromQuery, keyword]);

  useEffect(() => {
    if (renameDialog.open) {
      setRenameValue(renameDialog.kb?.name || "");
    }
  }, [renameDialog]);

  const handleSearch = () => {
    setPageNo(1);
    setKeyword(searchName.trim());
  };

  const handleRefresh = () => {
    setPageNo(1);
    loadKnowledgeBases(1, keyword);
    loadStats(keyword);
  };

  const handleDelete = async () => {
    if(mutating)return;
    if (!deleteTarget) return;

    setMutating(true);
    try {
      await deleteKnowledgeBase(deleteTarget.id);
      toast.success("删除成功");
      setDeleteTarget(null);
      setPageNo(1);
      setRefreshRevision(value=>value+1);
      await loadStats(keyword);
    } catch (error) {
      toast.error(getErrorMessage(error, "删除失败"));
      console.error(error);
    } finally {
      setMutating(false);
      setDeleteTarget(null);
    }
  };

  const formatStatValue = (value: number) => {
    if (statsLoading || statsError) return "—";
    return value.toLocaleString("zh-CN");
  };

  const renderEmbeddingModel = (model?: string) => {
    if (!model) return "-";
    const parts = model.split("-");
    if (parts.length < 2) {
      return <span className="text-sm text-foreground">{model}</span>;
    }
    const head = parts.slice(0, -1).join("-");
    const tail = parts[parts.length - 1];
    return (
      <div className="flex flex-col text-xs text-muted-foreground">
        <span className="font-medium text-foreground">{head}</span>
        <span>{tail}</span>
      </div>
    );
  };

  const getCollectionBadgeClass = (name?: string) => {
    const value = (name || "").toLowerCase();
    if (value.includes("biz")) {
      return "border-brand-200 bg-brand-50 text-brand-700";
    }
    if (value.includes("group")) {
      return "border-purple-200 bg-purple-50 text-purple-700";
    }
    return "border-border bg-secondary text-muted-foreground";
  };

  const handleRename = async () => {
    if(mutating)return;
    if (!renameDialog.kb) return;
    const nextName = renameValue.trim();
    if (!nextName) {
      toast.error("请输入知识库名称");
      return;
    }
    if (nextName === renameDialog.kb.name) {
      setRenameDialog({ open: false, kb: null });
      return;
    }
    setMutating(true);
    try {
      await renameKnowledgeBase(renameDialog.kb.id, nextName);
      toast.success("重命名成功");
      setRenameDialog({ open: false, kb: null });
      setRefreshRevision(value=>value+1);
    } catch (error) {
      toast.error(getErrorMessage(error, "重命名失败"));
      console.error(error);
    } finally {setMutating(false);}
  };

  return (
    <div className="admin-page">
      <ResourceError message={resourceError || statsError} stale={Boolean(pageData)} onRetry={()=>{void loadKnowledgeBases();void loadStats();}} />
      <div className="admin-page-header">
        <div>
          <h1 className="admin-page-title">知识库管理</h1>
          <p className="admin-page-subtitle">管理所有知识库及其文档</p>
        </div>
        <div className="admin-page-actions">
          <Input
            value={searchName}
            onChange={(event) => setSearchName(event.target.value)}
            placeholder="搜索知识库名称"
            className="w-[220px]"
          />
          <Button variant="outline" onClick={handleSearch}>
            搜索
          </Button>
          <Button variant="outline" onClick={handleRefresh}>
            <RefreshCw className="w-4 h-4 mr-2" />
            刷新
          </Button>
          <Button className="admin-primary-gradient" onClick={() => setCreateDialogOpen(true)}>
            <Plus className="w-4 h-4 mr-2" />
            新建知识库
          </Button>
        </div>
      </div>

      <div className="admin-stat-grid">
        {[
          { label: "知识库", value: stats.totalCount, icon: Database, scope: "全部" },
          { label: "文档数", value: stats.documentCount, icon: FileBarChart, scope: "全部" },
          { label: "含文档知识库", value: stats.activeCount, icon: FolderOpen, scope: "全部" },
          { label: "创建用户数", value: stats.creatorCount, icon: Layers, scope: "全部" }
        ].map((item) => {
          const Icon = item.icon;
          return (
            <div key={item.label} className="admin-stat-card">
              <div className="flex items-center gap-3">
                <div className="admin-stat-icon">
                  <Icon className="h-5 w-5" />
                </div>
                <div>
                  <div className="admin-stat-label">{item.label}</div>
                  <div className="admin-stat-value">{formatStatValue(item.value)}</div>
                </div>
              </div>
              <span className="admin-stat-scope admin-stat-scope--stamp">{item.scope}</span>
            </div>
          );
        })}
      </div>

      <Card>
        <CardContent className="pt-6">
          {loading && !pageData ? (
            <div className="text-center py-8 text-muted-foreground">加载中...</div>
          ) : resourceError && knowledgeBases.length === 0 ? null : knowledgeBases.length === 0 ? (
            <EmptyState title="还没有知识库" description="创建一个知识库，将文档整理为可检索的知识。" />
          ) : (
            <Table className="min-w-[980px]">
              <TableHeader>
                <TableRow>
                  <TableHead className="w-[200px]">名称</TableHead>
                  <TableHead className="w-[180px]">Embedding模型</TableHead>
                  <TableHead className="w-[220px]">Collection</TableHead>
                  <TableHead className="w-[90px]">文档数</TableHead>
                  <TableHead className="w-[120px]">负责人</TableHead>
                  <TableHead className="w-[160px]">创建时间</TableHead>
                  <TableHead className="w-[160px]">修改时间</TableHead>
                  <TableHead className="w-[150px] text-left">操作</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {knowledgeBases.map((kb) => (
                  <TableRow key={kb.id}>
                    <TableCell className="font-medium">
                      <button
                        type="button"
                        className="admin-link max-w-[200px] truncate"
                        onClick={() => navigate(`/admin/knowledge/${kb.id}`)}
                      >
                        {kb.name}
                      </button>
                      {kb.initStatus && kb.initStatus !== "ready" && (
                        <p className="mt-1 text-xs text-muted-foreground" title={kb.initError ?? undefined}>
                          {kb.initStatus === "failed" ? "初始化失败，稍后自动重试" : "资源初始化中"}
                        </p>
                      )}
                    </TableCell>
                    <TableCell>
                      {renderEmbeddingModel(kb.embeddingModel)}
                    </TableCell>
                    <TableCell>
                      {kb.collectionName ? (
                        <Badge
                          variant="outline"
                          className={cn("px-3 py-1", getCollectionBadgeClass(kb.collectionName))}
                        >
                          {kb.collectionName}
                        </Badge>
                      ) : (
                        "-"
                      )}
                    </TableCell>
                    <TableCell>{kb.documentCount ?? "-"}</TableCell>
                    <TableCell>{kb.createdBy || "-"}</TableCell>
                    <TableCell>
                      <RelativeTime value={kb.createTime} />
                    </TableCell>
                    <TableCell>
                      <RelativeTime value={kb.updateTime} />
                    </TableCell>
                    <TableCell className="text-center">
                      <div className="flex justify-center gap-2">
                        <Button variant="outline" size="sm" onClick={() => setProcessingBase(kb)}>文档处理</Button>
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() => {
                            setRenameDialog({ open: true, kb });
                          }}
                        >
                          <Pencil className="w-4 h-4 mr-0.1" />
                          编辑
                        </Button>
                        <Button
                          variant="ghost"
                          size="sm"
                          className="text-destructive hover:text-destructive"
                          onClick={() => setDeleteTarget(kb)}
                        >
                          <Trash2 className="w-4 h-4 mr-0.1" />
                          删除
                        </Button>
                      </div>
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          )}
        </CardContent>
      </Card>

      {/* 删除确认对话框 */}
      <AlertDialog open={!!deleteTarget} onOpenChange={() => setDeleteTarget(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除</AlertDialogTitle>
            <AlertDialogDescription>
              请先删除库内所有文档。知识库删除后当前不提供恢复入口，Collection 名称也不能复用。确定要继续吗？
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>取消</AlertDialogCancel>
            <AlertDialogAction disabled={mutating} onClick={handleDelete} className="bg-destructive text-destructive-foreground">
              删除
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>

      <Dialog open={renameDialog.open} onOpenChange={(open) => setRenameDialog({ open, kb: open ? renameDialog.kb : null })}>
        <DialogContent className="sm:max-w-[420px]" onOpenAutoFocus={(e) => e.preventDefault()} onCloseAutoFocus={(e) => { e.preventDefault(); requestAnimationFrame(() => (document.activeElement as HTMLElement)?.blur()); }}>
          <DialogHeader>
            <DialogTitle>重命名知识库</DialogTitle>
            <DialogDescription>修改知识库名称</DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            <label className="text-sm font-medium">名称</label>
            <Input disabled={mutating} value={renameValue} onChange={(event) => setRenameValue(event.target.value)} />
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRenameDialog({ open: false, kb: null })}>
              取消
            </Button>
            <Button disabled={mutating} onClick={handleRename}>保存</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {pageData ? (
        <div className="mt-4 flex flex-wrap items-center justify-between gap-2 text-sm text-muted-foreground">
          <span>共 {pageData.total} 条</span>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              onClick={() => setPageNo((prev) => Math.max(1, prev - 1))}
              disabled={pageData.current <= 1}
            >
              上一页
            </Button>
            <span>
              {pageData.current} / {Math.max(1,pageData.pages)}
            </span>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setPageNo((prev) => Math.min(pageData.pages || 1, prev + 1))}
              disabled={pageData.current >= pageData.pages}
            >
              下一页
            </Button>
          </div>
        </div>
      ) : null}

      {/* 创建知识库对话框 */}
      <KnowledgeProcessingDialog kb={processingBase} onClose={() => setProcessingBase(null)} onSaved={() => setRefreshRevision(v => v+1)} />
      <CreateKnowledgeBaseDialog
        open={createDialogOpen}
        onOpenChange={setCreateDialogOpen}
        onSuccess={() => {
          setPageNo(1);
          loadKnowledgeBases(1, keyword);
          loadStats(keyword);
        }}
      />
    </div>
  );
}
