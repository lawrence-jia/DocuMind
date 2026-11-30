import { useEffect, useState } from "react";
import { api } from "@/services/api";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle
} from "@/components/ui/dialog";
import type { Source, SourceLocator } from "@/types";

function box(locator: SourceLocator) {
  const value = locator.bbox;
  return value?.length === 4 &&
    value.every((n) => Number.isFinite(n) && n >= 0 && n <= 1) &&
    value[2] > value[0] &&
    value[3] > value[1]
    ? value
    : null;
}
export function SourcePagePreview({ source }: { source: Source }) {
  const positions = (source.sourceLocators || []).filter(
    (locator) =>
      locator.type === "pdf" &&
      Number.isInteger(locator.page) &&
      Number(locator.page) > 0 &&
      typeof locator.source_hash === "string" &&
      /^[a-f0-9]{64}$/.test(locator.source_hash)
  );
  const pages = [...new Set(positions.map((locator) => locator.page!))];
  const [page, setPage] = useState<number>();
  const [url, setUrl] = useState<string>();
  const [error, setError] = useState("");
  const hash = positions.find((locator) => locator.page === page)?.source_hash;
  useEffect(() => {
    if (page === undefined || !hash) return;
    const abort = new AbortController();
    let objectUrl: string | undefined;
    setUrl(undefined);
    setError("");
    api
      .get<unknown, Blob>(`/sources/docs/${encodeURIComponent(source.docId)}/pages/${page}`, {
        params: { hash },
        responseType: "blob",
        signal: abort.signal
      })
      .then((blob) => {
        if (!abort.signal.aborted) {
          objectUrl = URL.createObjectURL(blob);
          setUrl(objectUrl);
        }
      })
      .catch(() => {
        if (!abort.signal.aborted)
          setError("无法加载原件页面：文档可能已更新、禁用或删除，请重新检索。");
      });
    return () => {
      abort.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [page, hash, source.docId]);
  if (!pages.length) return null;
  const regions = positions.filter((locator) => locator.page === page && box(locator));
  return (
    <>
      <div className="mt-2 flex flex-wrap gap-2">
        {pages.map((number) => (
          <button
            key={number}
            type="button"
            className="rounded border px-2 py-1 text-xs text-primary hover:bg-accent"
            onClick={() => setPage(number)}
          >
            查看原件第 {number} 页
          </button>
        ))}
      </div>
      <Dialog
        open={page !== undefined}
        onOpenChange={(open) => {
          if (!open) setPage(undefined);
        }}
      >
        <DialogContent className="flex h-[90vh] max-w-5xl flex-col overflow-hidden">
          <DialogHeader>
            <DialogTitle>
              {source.docName || "PDF 原件"} · 第 {page} 页
            </DialogTitle>
            <DialogDescription>
              {regions.length
                ? "标记区域来自解析或 OCR 实测坐标。"
                : "此处仅有页级定位，展示整页原件。"}
            </DialogDescription>
          </DialogHeader>
          <div className="min-h-0 flex-1 overflow-auto">
            {error ? (
              <p role="alert" className="text-sm text-destructive">
                {error}
              </p>
            ) : url ? (
              <div className="relative mx-auto w-fit max-w-full">
                <img
                  src={url}
                  alt={`原件第 ${page} 页`}
                  className="block max-w-full"
                  onError={() => setError("原件页面无法显示，请重新加载或重新检索。")}
                  onLoad={(event) =>
                    event.currentTarget.parentElement
                      ?.querySelector("[aria-label=来源高亮区域]")
                      ?.scrollIntoView({ block: "center" })
                  }
                />
                {regions.map((locator, index) => {
                  const [x0, y0, x1, y1] = box(locator)!;
                  return (
                    <div
                      key={index}
                      title={locator.quote}
                      aria-label="来源高亮区域"
                      className="pointer-events-none absolute border border-amber-500 bg-amber-300/30"
                      style={{
                        left: `${x0 * 100}%`,
                        top: `${y0 * 100}%`,
                        width: `${(x1 - x0) * 100}%`,
                        height: `${(y1 - y0) * 100}%`
                      }}
                    />
                  );
                })}
              </div>
            ) : (
              <p className="p-4 text-sm text-muted-foreground">正在加载原件页面…</p>
            )}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
