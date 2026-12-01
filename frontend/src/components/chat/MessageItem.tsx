import * as React from "react";
import { BookOpenText } from "lucide-react";

import { BrandMark } from "@/components/common/BrandMark";
import { DocumentImage } from "@/components/chat/DocumentImage";
import { AttachmentPreview } from "@/components/chat/AttachmentPreview";
import { ResourceLink } from "@/components/chat/ResourceLink";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";
import { groupSources } from "@/components/chat/sourceUtils";
import type { Message } from "@/types";

interface MessageItemProps {
  message: Message;
  isLast?: boolean;
  onOpenSources?: (messageId: string, index?: number) => void;
}

export const MessageItem = React.memo(function MessageItem({ message, onOpenSources }: MessageItemProps) {
  const isUser = message.role === "user";
  const hasContent = message.content.trim().length > 0;
  const ragStageLabel = message.ragStage && {
    understand: "正在理解问题",
    retrieve: "正在检索知识库",
    answer: "正在组织回答"
  }[message.ragStage];
  const isWaiting = message.status === "streaming" && !hasContent;

  if (isUser) {
    return (
      <div className="flex">
        <div className="user-message">
          {message.images?.length ? <div className="mb-3 grid max-w-lg grid-cols-2 gap-2">{message.images.map(image => <DocumentImage key={image.id} src={image.url} alt={image.name} />)}</div> : null}
          {message.attachments?.length ? <div className="mb-3 flex flex-wrap gap-2">{message.attachments.map(file => <div key={file.id} className="rounded-lg border border-border bg-background/60 px-3 py-2 text-xs">
            {file.expiresAt && Date.parse(file.expiresAt) < Date.now() ? <span>{file.name}（已过期）</span> : <span className="inline-flex items-center gap-2"><ResourceLink reference={file.url} name={file.name}>{file.name}</ResourceLink><AttachmentPreview file={file} /></span>}
          </div>)}</div> : null}
          <p className="whitespace-pre-wrap break-words">{message.content}</p>
        </div>
      </div>
    );
  }

  return (
    <div className="group flex">
      <div className="min-w-0 flex-1 space-y-4">
        <div className="assistant-mark"><BrandMark className="h-6 w-6" /><span>DocuMind</span></div>
        <div className="space-y-2">
          {isWaiting ? (
            <div className="ai-wait" role="status" aria-label={ragStageLabel ?? "等待处理"}>
              {ragStageLabel && <span className="mr-2 text-xs text-muted-foreground">{ragStageLabel}</span>}
              <span className="ai-wait-dots" aria-hidden="true">
                <span className="ai-wait-dot" />
                <span className="ai-wait-dot" />
                <span className="ai-wait-dot" />
              </span>
            </div>
          ) : null}
          {hasContent ? (
            <MarkdownRenderer
              content={message.content}
              sourceIndexes={(message.sources ?? []).map((source) => source.index)}
              onOpenSource={(index) => onOpenSources?.(message.id, index)}
            />
          ) : null}
          {message.status === "error" ? (
            <p className="text-xs text-rose-500">{message.errorMessage || "生成已中断。"}</p>
          ) : null}
          {message.status === "cancelled" ? <p className="text-xs text-muted-foreground">已停止生成</p> : null}
          {message.status === "streaming" && hasContent ? <p className="text-xs text-muted-foreground">生成中…</p> : null}
          {message.sources?.length ? (
            <button
              type="button"
              onClick={() => onOpenSources?.(message.id)}
              className="inline-flex min-h-9 items-center gap-2 rounded-lg border border-border/80 bg-card px-3 py-1.5 text-xs font-medium text-muted-foreground hover:border-border hover:bg-accent/40 hover:text-[var(--accent-secondary)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <BookOpenText className="h-3.5 w-3.5" aria-hidden="true" />
              <span>参考来源</span>
              <span className="text-[var(--accent-primary)]">{groupSources(message.sources).length} 篇</span>
            </button>
          ) : null}
        </div>
      </div>
    </div>
  );
});
