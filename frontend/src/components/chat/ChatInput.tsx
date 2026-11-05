import * as React from "react";
import { ArrowUp, Brain, Square } from "lucide-react";

import { Textarea } from "@/components/ui/textarea";
import { useChatStore } from "@/stores/chatStore";

export function ChatInput() {
  const [value, setValue] = React.useState("");
  const [isFocused, setIsFocused] = React.useState(false);
  const isComposingRef = React.useRef(false);
  const textareaRef = React.useRef<HTMLTextAreaElement | null>(null);
  const {
    sendMessage,
    isStreaming,
    cancelGeneration,
    selectedKnowledgeBaseId,
    cancelRequested,
    isLoading,
    messages,
    inputFocusKey
  } = useChatStore();
  const hasBackgroundTask = !isStreaming && messages.some((message) => message.role === "assistant" && message.status === "streaming");

  const focusInput = React.useCallback(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.focus({ preventScroll: true });
  }, []);

  const adjustHeight = React.useCallback(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    const next = Math.min(el.scrollHeight, 160);
    el.style.height = `${next}px`;
  }, []);

  React.useEffect(() => {
    adjustHeight();
  }, [value, adjustHeight]);

  React.useEffect(() => {
    if (!inputFocusKey) return;
    focusInput();
  }, [inputFocusKey, focusInput]);

  const handleSubmit = async () => {
    if (isStreaming) {
      cancelGeneration();
      focusInput();
      return;
    }
    if (!value.trim() || isLoading || hasBackgroundTask) return;
    const next = value;
    setValue("");
    focusInput();
    await sendMessage(next);
    focusInput();
  };

  const hasContent = value.trim().length > 0;

  return (
    <div className="space-y-3">
      <div className="message-composer" data-focused={isFocused}>
        <div className="relative">
          <Textarea
            ref={textareaRef}
            value={value}
            onChange={(event) => setValue(event.target.value)}
            placeholder="输入你的问题..."
            className="composer-textarea min-h-[44px]"
            rows={1}
            onFocus={() => setIsFocused(true)}
            onBlur={() => setIsFocused(false)}
            onCompositionStart={() => {
              isComposingRef.current = true;
            }}
            onCompositionEnd={() => {
              isComposingRef.current = false;
            }}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey) {
                const nativeEvent = event.nativeEvent as KeyboardEvent;
                if (
                  nativeEvent.isComposing ||
                  isComposingRef.current ||
                  nativeEvent.keyCode === 229
                ) {
                  return;
                }
                event.preventDefault();
                handleSubmit();
              }
            }}
            aria-label="聊天输入框"
          />
        </div>
        <div className="mt-3 flex items-center justify-between gap-3 px-1 pb-1">
          <button
            type="button"
            disabled
            title="深度思考暂未开放"
            className="composer-toggle"
          >
            <span className="inline-flex items-center gap-2">
              <Brain className="h-4 w-4" />
              深度思考
            </span>
          </button>
          <button
            type="button"
            onClick={handleSubmit}
            disabled={isStreaming ? cancelRequested : !hasContent || isLoading || hasBackgroundTask}
            aria-label={isStreaming ? "停止生成" : "发送消息"}
            className="composer-send"
            data-streaming={isStreaming}
          >
            {isStreaming ? <Square className="h-4 w-4" /> : <ArrowUp className="h-5 w-5" />}
          </button>
        </div>
      </div>
      {selectedKnowledgeBaseId == null ? <p className="text-xs text-muted-foreground">自动路由会按意图匹配知识库，也可在上方手动选库。</p> : null}
      <p className="text-center text-[11px] text-muted-foreground">
        <kbd className="rounded bg-secondary px-1.5 py-0.5 text-muted-foreground">Enter</kbd> 发送
        <span className="px-1.5">·</span>
        <kbd className="rounded bg-secondary px-1.5 py-0.5 text-muted-foreground">
          Shift + Enter
        </kbd>{" "}
        换行
        {isStreaming ? <span className="ml-2 animate-pulse-soft">生成中...</span> : null}
      </p>
    </div>
  );
}
