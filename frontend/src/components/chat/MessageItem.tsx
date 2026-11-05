import * as React from "react";
import { BookOpenText, Brain, ChevronDown } from "lucide-react";

import { BrandMark } from "@/components/common/BrandMark";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";
import { ThinkingIndicator } from "@/components/chat/ThinkingIndicator";
import { groupSources } from "@/components/chat/sourceUtils";
import { cn } from "@/lib/utils";
import type { Message } from "@/types";

interface MessageItemProps {
  message: Message;
  isLast?: boolean;
  onOpenSources?: (messageId: string, index?: number) => void;
}

export const MessageItem = React.memo(function MessageItem({ message, onOpenSources }: MessageItemProps) {
  const isUser = message.role === "user";
  const isThinking = Boolean(message.isThinking);
  const [thinkingExpanded, setThinkingExpanded] = React.useState(false);
  const hasThinking = Boolean(message.thinking && message.thinking.trim().length > 0);
  const hasContent = message.content.trim().length > 0;
  const isWaiting = message.status === "streaming" && !isThinking && !hasContent;

  if (isUser) {
    return (
      <div className="flex">
        <div className="user-message">
          <p className="whitespace-pre-wrap break-words">{message.content}</p>
        </div>
      </div>
    );
  }

  const thinkingDuration = message.thinkingDuration ? `${message.thinkingDuration}秒` : "";
  return (
    <div className="group flex">
      <div className="min-w-0 flex-1 space-y-4">
        <div className="assistant-mark"><BrandMark className="h-6 w-6" /><span>DocuMind</span></div>
        {isThinking ? (
          <ThinkingIndicator content={message.thinking} duration={message.thinkingDuration} />
        ) : null}
        {!isThinking && hasThinking ? (
          <div className="thinking-panel overflow-hidden">
            <button
              type="button"
              onClick={() => setThinkingExpanded((prev) => !prev)}
              className="flex w-full items-center gap-2 px-4 py-3 text-left transition-colors hover:bg-[#C4D5C6]/30"
            >
              <div className="flex flex-1 items-center gap-2">
                <div className="flex h-7 w-7 items-center justify-center rounded-lg bg-[#C4D5C6]">
                  <Brain className="h-4 w-4 text-[#294D41]" />
                </div>
                <span className="text-sm font-medium text-[#294D41]">深度思考</span>
                {thinkingDuration ? (
                  <span className="rounded-full bg-[#C4D5C6] px-2 py-0.5 text-xs text-[#294D41]">
                    {thinkingDuration}
                  </span>
                ) : null}
              </div>
              <ChevronDown
                className={cn(
                  "h-4 w-4 text-[#356052] transition-transform",
                  thinkingExpanded && "rotate-180"
                )}
              />
            </button>
            {thinkingExpanded ? (
              <div className="border-t border-[#C4D5C6] px-4 pb-4">
                <div className="mt-3 whitespace-pre-wrap text-sm leading-relaxed text-[#244236]">
                  {message.thinking}
                </div>
              </div>
            ) : null}
          </div>
        ) : null}
        <div className="space-y-2">
          {isWaiting ? (
            <div className="ai-wait" aria-label="生成中">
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
              className="inline-flex min-h-9 items-center gap-2 rounded-lg border border-border/80 bg-white px-3 py-1.5 text-xs font-medium text-muted-foreground hover:border-[#c4d5c6] hover:bg-[#e4ede3]/40 hover:text-[#294d41] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <BookOpenText className="h-3.5 w-3.5" aria-hidden="true" />
              <span>参考来源</span>
              <span className="text-[#356052]">{groupSources(message.sources).length} 篇</span>
            </button>
          ) : null}
        </div>
      </div>
    </div>
  );
});
