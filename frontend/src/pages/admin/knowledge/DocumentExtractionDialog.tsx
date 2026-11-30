import { ChunkPreviewPanel } from "./ChunkPreviewPanel";
import { useCallback, useEffect, useMemo, useState } from "react";
import { Loader2, RefreshCw } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle
} from "@/components/ui/dialog";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";
import { getErrorMessage } from "@/utils/error";
import {
  parseDocument,
  type DocumentExtractionView,
  type KnowledgeDocument
} from "@/services/knowledgeService";

export function DocumentExtractionDialog({
  document,
  onClose
}: {
  document: KnowledgeDocument | null;
  onClose: () => void;
}) {
  const documentId = document?.id;
  const [result, setResult] = useState<DocumentExtractionView | null>(null);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);
  const [revision, setRevision] = useState(0);
  const reload = useCallback(() => setRevision((value) => value + 1), []);
  useEffect(() => {
    if (documentId == null) {
      setResult(null);
      setRevision(0);
      return;
    }
    const abort = new AbortController();
    setLoading(true);
    setError("");
    setResult(null);
    parseDocument(documentId, revision > 0, abort.signal)
      .then(setResult)
      .catch((error) => {
        if (!abort.signal.aborted) setError(getErrorMessage(error, "文档提取失败"));
      })
      .finally(() => {
        if (!abort.signal.aborted) setLoading(false);
      });
    return () => abort.abort();
  }, [documentId, revision]);

  const extracted = result?.document;
  const sourceHash = String(extracted?.metadata.source_sha256 || "");
  const warnings = [
    ...(Array.isArray(extracted?.metadata.warnings) ? extracted.metadata.warnings.map(String) : []),
    ...(extracted?.metadata.source_warning ? [String(extracted.metadata.source_warning)] : [])
  ];
  const characters = useMemo(() => Array.from(extracted?.markdown || ""), [extracted?.markdown]);
  return (
    <Dialog
      open={Boolean(document)}
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="flex h-[85vh] max-w-5xl flex-col overflow-hidden">
        <DialogHeader>
          <DialogTitle>文档提取 · {document?.docName}</DialogTitle>
          <DialogDescription>
            查看切块前的正文、图片和原文位置。图片 OCR 与描述在切块后异步生成，作为子块参与检索。
          </DialogDescription>
        </DialogHeader>
        <div className="flex flex-wrap items-center gap-3 text-xs text-muted-foreground">
          {extracted && (
            <>
              <span>
                引擎：
                {(
                  {
                    simple: "轻量文本解析",
                    builtin: "通用文档解析",
                    enhanced: "外部增强解析"
                  } as Record<string, string>
                )[extracted.engine] || extracted.engine}
              </span>
              <span>{extracted.assets.length} 张图片</span>
              <span>{extracted.sourceBlocks.length} 处来源定位</span>
              {extracted.metadata.page_count != null && (
                <span>{String(extracted.metadata.page_count)} 页</span>
              )}
              {Number(extracted.metadata.scanned_page_count) > 0 && (
                <span>{String(extracted.metadata.scanned_page_count)} 页扫描件</span>
              )}
            </>
          )}
          <Button
            variant="outline"
            size="sm"
            className="ml-auto"
            disabled={loading || ["running", "finalizing"].includes(document?.status ?? "")}
            onClick={reload}
          >
            <RefreshCw className="mr-1 h-3 w-3" />
            重新提取
          </Button>
        </div>
        {sourceHash && (
          <p className="truncate text-xs text-muted-foreground" title={sourceHash}>
            原件 SHA-256：{sourceHash}
          </p>
        )}
        {warnings.length > 0 && (
          <div
            role="status"
            className="rounded-md bg-muted px-3 py-2 text-xs text-muted-foreground"
          >
            {warnings.map((warning, i) => (
              <p key={i}>{warning}</p>
            ))}
          </div>
        )}
        {loading ? (
          <div
            role="status"
            className="flex flex-1 flex-col items-center justify-center gap-3 text-sm text-muted-foreground"
          >
            <Loader2 className="h-6 w-6 animate-spin" />
            正在解析文档并识别图片文字，大型扫描件可能需要几分钟…
          </div>
        ) : error ? (
          <div
            role="alert"
            className="rounded-lg border border-destructive/30 p-4 text-sm text-destructive"
          >
            {error}
          </div>
        ) : extracted ? (
          <Tabs defaultValue="preview" className="flex min-h-0 flex-1 flex-col">
            <TabsList className="self-start">
              <TabsTrigger value="preview">提取正文</TabsTrigger>
              <TabsTrigger value="markdown">Markdown</TabsTrigger>
              <TabsTrigger value="sources">来源定位</TabsTrigger>
              <TabsTrigger value="chunks">分块预览</TabsTrigger>
            </TabsList>
            <TabsContent value="preview" className="min-h-0 flex-1 overflow-auto p-3">
              <MarkdownRenderer content={extracted.markdown} />
            </TabsContent>
            <TabsContent value="markdown" className="min-h-0 flex-1 overflow-auto">
              <pre className="whitespace-pre-wrap p-3 text-xs">{extracted.markdown}</pre>
            </TabsContent>
            <TabsContent value="chunks" className="min-h-0 flex-1 overflow-auto p-3">
              <ChunkPreviewPanel key={documentId} docId={documentId!} />
            </TabsContent>
            <TabsContent value="sources" className="min-h-0 flex-1 overflow-auto p-3">
              {extracted.sourceBlocks.length ? (
                <div className="space-y-3">
                  {extracted.sourceBlocks.slice(0, 200).map((block, i) => (
                    <div key={i} className="rounded-md border p-3 text-xs">
                      <div className="mb-2 font-medium text-muted-foreground">
                        {block.locator.page != null
                          ? `第 ${block.locator.page} 页`
                          : block.locator.slide != null
                            ? `第 ${block.locator.slide} 张幻灯片`
                            : block.locator.part != null
                              ? `章节 ${block.locator.part}`
                              : block.locator.block != null
                                ? `第 ${block.locator.block} 个原文块`
                                : block.locator.sheet != null
                                  ? `工作表 ${block.locator.sheet} · 第 ${block.locator.row_start} 行`
                                  : block.locator.row != null
                                    ? `第 ${block.locator.row} 行`
                                    : "文档原文"}
                        {block.locator.bbox != null && " · 含区域坐标"}
                      </div>
                      <p className="whitespace-pre-wrap">
                        {characters
                          .slice(block.start, Math.min(block.end, block.start + 200))
                          .join("")}
                      </p>
                    </div>
                  ))}
                  {extracted.sourceBlocks.length > 200 && (
                    <p className="text-xs text-muted-foreground">
                      预览前 200 处定位，完整结果已保存。
                    </p>
                  )}
                </div>
              ) : (
                <p className="text-sm text-muted-foreground">此格式或解析引擎未提供原文定位。</p>
              )}
            </TabsContent>
          </Tabs>
        ) : null}
      </DialogContent>
    </Dialog>
  );
}
