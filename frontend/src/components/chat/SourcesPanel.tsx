import * as React from "react";
import { BookOpenText, ChevronDown, FileText, X } from "lucide-react";

import { Dialog, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { groupSources, sourceExcerpt } from "@/components/chat/sourceUtils";
import { cn } from "@/lib/utils";
import { SourcePagePreview } from "@/components/chat/SourcePagePreview";
import type { Source } from "@/types";

interface SourcesPanelProps {
  sources: Source[];
  selectedIndex?: number;
  selectionKey: number;
  onClose: () => void;
}

function useDesktop() {
  const [desktop, setDesktop] = React.useState(
    () => window.matchMedia("(min-width: 1024px)").matches
  );
  React.useEffect(() => {
    const media = window.matchMedia("(min-width: 1024px)");
    const update = () => setDesktop(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, []);
  return desktop;
}

export function SourcesPanel({ sources, selectedIndex, selectionKey, onClose }: SourcesPanelProps) {
  const desktop = useDesktop();
  const documents = React.useMemo(() => groupSources(sources), [sources]);
  const [expanded, setExpanded] = React.useState<string | null>(null);
  const bodyRef = React.useRef<HTMLDivElement>(null);
  const titleRef = React.useRef<HTMLHeadingElement>(null);

  React.useEffect(() => {
    const matching = documents.find((document) =>
      document.sources.some((source) => source.index === selectedIndex)
    );
    setExpanded(matching?.key ?? null);
    if (desktop) titleRef.current?.focus();
  }, [selectionKey, selectedIndex, documents, desktop]);

  React.useEffect(() => {
    if (selectedIndex == null || !expanded) return;
    const frame = window.requestAnimationFrame(() => {
      bodyRef.current
        ?.querySelector(`[data-source-index="${selectedIndex}"]`)
        ?.scrollIntoView({ block: "nearest" });
    });
    return () => window.cancelAnimationFrame(frame);
  }, [expanded, selectedIndex, selectionKey]);

  React.useEffect(() => {
    if (!desktop) return;
    const handle = (event: KeyboardEvent) => {
      if (event.key === "Escape") onClose();
    };
    document.addEventListener("keydown", handle);
    return () => document.removeEventListener("keydown", handle);
  }, [desktop, onClose]);

  const content = (
    <>
      <header className="flex items-start gap-3 border-b border-border px-5 py-5">
        <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-accent text-[var(--accent-primary)]">
          <BookOpenText className="h-[18px] w-[18px]" aria-hidden="true" />
        </div>
        <div className="min-w-0 flex-1">
          {desktop ? (
            <h2
              ref={titleRef}
              tabIndex={-1}
              className="text-[15px] font-semibold text-foreground outline-none"
            >
              参考来源
            </h2>
          ) : (
            <DialogTitle className="text-[15px]">参考来源</DialogTitle>
          )}
          {desktop ? (
            <p className="mt-1 text-xs text-muted-foreground">
              {documents.length} 篇文档 · 依据本次回答的引用快照
            </p>
          ) : (
            <DialogDescription className="mt-1 text-xs">
              {documents.length} 篇文档 · 依据本次回答的引用快照
            </DialogDescription>
          )}
        </div>
        <button
          type="button"
          onClick={onClose}
          aria-label="关闭参考来源"
          className="rounded-lg p-1.5 text-muted-foreground hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <X className="h-[18px] w-[18px]" />
        </button>
      </header>
      <div ref={bodyRef} className="min-h-0 flex-1 overflow-y-auto px-3 py-4">
        <ol className="space-y-2">
          {documents.map((document) => {
            const open = expanded === document.key;
            const excerpt = sourceExcerpt(document.sources[0]);
            return (
              <li
                key={document.key}
                className="rounded-xl border border-border/70 bg-background/45"
              >
                <button
                  type="button"
                  onClick={() => setExpanded(open ? null : document.key)}
                  aria-expanded={open}
                  className="flex w-full items-start gap-3 rounded-xl p-3 text-left hover:bg-accent/40 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                >
                  <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-card text-[var(--accent-primary)]">
                    <FileText className="h-4 w-4" aria-hidden="true" />
                  </span>
                  <span className="min-w-0 flex-1">
                    <span className="block break-words text-sm font-semibold leading-5 text-foreground">
                      {document.name}
                    </span>
                    <span className="mt-1 block text-xs text-muted-foreground">
                      {document.fileType ? `${document.fileType.toUpperCase()} · ` : ""}
                      {document.sources.length} 处引用
                    </span>
                    {excerpt ? (
                      <span className="mt-2 line-clamp-3 block break-words text-xs leading-5 text-muted-foreground">
                        {excerpt}
                      </span>
                    ) : null}
                  </span>
                  <ChevronDown
                    className={cn(
                      "mt-1 h-4 w-4 shrink-0 text-muted-foreground transition-transform",
                      open && "rotate-180"
                    )}
                    aria-hidden="true"
                  />
                </button>
                {open ? (
                  <ol className="space-y-3 border-t border-border/70 px-3 pb-4 pt-3">
                    {document.sources.map((source, index) => (
                      <li
                        key={`${source.index}-${source.chunkId}-${index}`}
                        data-source-index={source.index}
                        className={cn(
                          "rounded-lg px-2 py-1",
                          source.index === selectedIndex && "bg-accent"
                        )}
                      >
                        <span className="text-xs font-semibold text-[var(--accent-primary)]">
                          来源 {source.index}
                        </span>
                        {(source.contextChunkIds?.length ?? 0) > 1 && <span className="ml-2 text-xs text-muted-foreground">含上下文与关联证据</span>}
                        <p className="mt-1 whitespace-pre-wrap break-words text-xs leading-5 text-foreground/80">
                          {source.snippet || "暂无片段内容"}
                        </p>
                        <SourcePagePreview source={source} />
                      </li>
                    ))}
                  </ol>
                ) : null}
              </li>
            );
          })}
        </ol>
      </div>
    </>
  );

  if (desktop) {
    return (
      <aside
        aria-label="参考来源"
        className="flex h-full w-[360px] shrink-0 flex-col border-l border-border bg-card"
      >
        {content}
      </aside>
    );
  }
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent
        hideClose
        className="left-auto right-0 top-0 flex h-dvh max-h-none w-[min(380px,100vw)] max-w-none translate-x-0 translate-y-0 flex-col gap-0 rounded-none p-0"
      >
        {content}
      </DialogContent>
    </Dialog>
  );
}
