import * as React from "react";
import { ArrowUp, Brain, Square } from "lucide-react";

import { BrandMark } from "@/components/common/BrandMark";
import { useChatStore } from "@/stores/chatStore";


export function WelcomeScreen() {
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
    isLoading
  } = useChatStore();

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

  const handleSubmit = async () => {
    if (isStreaming) {
      cancelGeneration();
      focusInput();
      return;
    }
    if (!value.trim() || isLoading) return;
    const next = value;
    setValue("");
    focusInput();
    await sendMessage(next);
    focusInput();
  };

  const hasContent = value.trim().length > 0;

  return (
    <div className="welcome-screen flex h-full overflow-y-auto px-5 py-10 sm:px-8">
      <div className="m-auto w-full max-w-[720px] py-8">
        <div className="mb-8 sm:mb-10">
          <BrandMark className="mb-6 h-14 w-14 sm:h-16 sm:w-16" />
          <h1 className="font-display text-[34px] leading-[1.4] tracking-tight sm:text-[44px]">
            从知识中，找到答案。
          </h1>
          <p className="mt-3 text-sm leading-7 text-muted-foreground sm:text-[15px]">
            一个好问题，是新发现的开始。让我们一起连接知识与想法。
          </p>
        </div>
        <div className="message-composer" data-focused={isFocused}>
          <textarea
            ref={textareaRef}
            value={value}
            onChange={(event) => setValue(event.target.value)}
            placeholder="你想了解什么？"
            className="composer-textarea"
            rows={2}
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
                )
                  return;
                event.preventDefault();
                handleSubmit();
              }
            }}
            aria-label="发送消息"
          />
          <div className="flex items-center justify-between gap-3 px-1 pb-1 pt-3">
            <button
              type="button"
              disabled
              title="深度思考暂未开放"
              className="composer-toggle"
            >
              <Brain className="h-4 w-4" />
              深度思考
            </button>
            <button
              type="button"
              onClick={handleSubmit}
              disabled={isStreaming ? cancelRequested : !hasContent || isLoading}
              aria-label={isStreaming ? "停止生成" : "发送消息"}
              className="composer-send"
              data-streaming={isStreaming}
            >
              {isStreaming ? <Square className="h-4 w-4" /> : <ArrowUp className="h-5 w-5" />}
            </button>
          </div>
        </div>
        {selectedKnowledgeBaseId == null ? <p className="mt-3 text-xs text-muted-foreground">自动路由会按意图匹配知识库，也可在上方手动选库。</p> : null}
        <p className="mt-7 text-center text-[11px] leading-6 text-muted-foreground">
          Enter 发送，Shift + Enter 换行。重要信息请结合原始文档核实。
        </p>
      </div>
    </div>
  );
}
