import * as React from "react";
import { ArrowUp, ArrowUpRight, BookOpen, Brain, Square } from "lucide-react";

import { listSampleQuestions } from "@/services/sampleQuestionService";
import { BrandMark } from "@/components/common/BrandMark";
import { cn } from "@/lib/utils";
import { useChatStore } from "@/stores/chatStore";

type PromptPreset = {
  id?: string;
  title: string;
  description: string;
  prompt: string;
  icon: React.ComponentType<{ className?: string }>;
};


export function WelcomeScreen() {
  const [value, setValue] = React.useState("");
  const [isFocused, setIsFocused] = React.useState(false);
  const [promptPresets, setPromptPresets] = React.useState<PromptPreset[]>([]);
  const [sampleState, setSampleState] = React.useState<"loading" | "ready" | "error">("loading");
  const [sampleVersion, setSampleVersion] = React.useState(0);
  React.useEffect(() => {
    let active = true;
    setSampleState("loading");
    listSampleQuestions().then(items => {
      if (!active) return;
      setPromptPresets(items.map(item => ({ id: item.id, title: item.title || item.question, description: item.description || item.question, prompt: item.question, icon: BookOpen })));
      setSampleState("ready");
    }).catch(() => { if (active) setSampleState("error"); });
    return () => { active = false; };
  }, [sampleVersion]);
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

  const applyPreset = React.useCallback(
    (prompt: string) => {
      if (isStreaming) return;
      setValue(prompt);
      focusInput();
    },
    [isStreaming, focusInput]
  );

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
        <div className="mt-8 sm:mt-10">
          <p className="mb-3 text-xs text-muted-foreground">不妨从这里开始</p>
          <div className="grid gap-2 sm:grid-cols-3 sm:gap-3">
            {sampleState === "loading" ? <p className="text-sm text-muted-foreground">加载样例问题中…</p> : null}
            {sampleState === "error" ? <button type="button" className="text-sm text-rose-600" onClick={() => setSampleVersion(v => v + 1)}>样例问题加载失败，点击重试</button> : null}
            {sampleState === "ready" && !promptPresets.length ? <p className="text-sm text-muted-foreground">暂无样例问题，可以直接输入你的问题。</p> : null}
            {sampleState === "ready" && promptPresets.map((preset) => {
              const Icon = preset.icon;
              return (
                <button
                  key={preset.id ?? preset.title}
                  type="button"
                  onClick={() => applyPreset(preset.prompt)}
                  disabled={isStreaming}
                  className={cn(
                    "group flex flex-col items-start rounded-xl border border-border/80 bg-transparent p-4 text-left transition-colors hover:border-brand-300 hover:bg-white",
                    isStreaming && "opacity-60"
                  )}
                >
                  <div className="mb-3 flex w-full items-center justify-between">
                    <Icon className="h-[18px] w-[18px] text-brand-700" />
                    <ArrowUpRight className="h-3.5 w-3.5 text-slate-400 group-hover:text-brand-700" />
                  </div>
                  <span className="text-[13px] font-medium">{preset.title}</span>
                  <span className="mt-1 text-xs leading-6 text-muted-foreground">
                    {preset.description}
                  </span>
                </button>
              );
            })}
          </div>
        </div>
        <p className="mt-7 text-center text-[11px] leading-6 text-muted-foreground">
          Enter 发送，Shift + Enter 换行。重要信息请结合原始文档核实。
        </p>
      </div>
    </div>
  );
}
