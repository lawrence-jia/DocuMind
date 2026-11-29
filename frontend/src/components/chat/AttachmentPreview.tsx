import { useEffect, useState } from "react";
import { Eye, Loader2 } from "lucide-react";
import { api } from "@/services/api";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle
} from "@/components/ui/dialog";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";
import type { ChatAttachment } from "@/types";
export function AttachmentPreview({ file }: { file: ChatAttachment }) {
  const [open, setOpen] = useState(false);
  const [markdown, setMarkdown] = useState<string>();
  const [error, setError] = useState("");
  useEffect(() => {
    if (!open) return;
    const abort = new AbortController();
    setMarkdown(undefined);
    setError("");
    api
      .get<unknown, { markdown: string }>(`/chat/attachments/${file.id}/extraction`, {
        signal: abort.signal
      })
      .then((result) => setMarkdown(result.markdown))
      .catch(() => {
        if (!abort.signal.aborted) setError("附件不存在、已过期或暂时无法预览");
      });
    return () => abort.abort();
  }, [open, file.id]);
  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        title="查看附件提取结果"
        aria-label={`预览 ${file.name}`}
        className="rounded p-1 text-muted-foreground hover:bg-accent"
      >
        <Eye className="h-3.5 w-3.5" />
      </button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent className="flex h-[80vh] max-w-4xl flex-col overflow-hidden">
          <DialogHeader>
            <DialogTitle>{file.name}</DialogTitle>
            <DialogDescription>
              查看本次附件提取的正文与图片。临时文档到期后自动清理。
            </DialogDescription>
          </DialogHeader>
          <div className="min-h-0 flex-1 overflow-auto p-2">
            {error ? (
              <p role="alert" className="text-sm text-destructive">
                {error}
              </p>
            ) : markdown === undefined ? (
              <Loader2 aria-label="正在加载附件" className="animate-spin" />
            ) : (
              <MarkdownRenderer content={markdown} />
            )}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
