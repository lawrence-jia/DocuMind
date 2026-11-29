import * as React from "react";
import { ArrowUp, Square, Paperclip, X, Loader2, FileText } from "lucide-react";

import { Textarea } from "@/components/ui/textarea";
import { useChatAttachments } from "@/hooks/useChatAttachments";
import { AttachmentPreview } from "@/components/chat/AttachmentPreview";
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
    selectedKnowledgeBaseIds,
    directChat,
    cancelRequested,
    isLoading,
    messages,
    inputFocusKey,
    currentSessionId
  } = useChatStore();
  const attachments = useChatAttachments(currentSessionId);
  const fileInput = React.useRef<HTMLInputElement>(null);
  const [dragging, setDragging] = React.useState(false);
  const uploading = attachments.pending.some((file) => file.status !== "ready");
  const hasBackgroundTask =
    !isStreaming &&
    messages.some((message) => message.role === "assistant" && message.status === "streaming");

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
    if (
      (!value.trim() && !attachments.pending.length) ||
      uploading ||
      isLoading ||
      hasBackgroundTask
    )
      return;
    const next = value.trim() || "请分析附件内容";
    const selected = attachments.pending;
    const revision = attachments.revision();
    attachments.clear();
    setValue("");
    focusInput();
    const accepted = await sendMessage(
      next,
      selected.flatMap((file) => (file.value ? [file.value] : []))
    );
    if (!accepted) {
      attachments.restore(selected, revision);
      if (attachments.revision() === revision) setValue((previous) => previous || next);
    }
    focusInput();
  };

  const hasContent = value.trim().length > 0 || attachments.pending.length > 0;

  return (
    <div className="space-y-3">
      <div
        className="message-composer"
        data-focused={isFocused}
        data-dragging={dragging || undefined}
        onDragOver={(event) => {
          if (event.dataTransfer.types.includes("Files")) {
            event.preventDefault();
            setDragging(true);
          }
        }}
        onDragLeave={(event) => {
          if (!event.currentTarget.contains(event.relatedTarget as Node)) setDragging(false);
        }}
        onDrop={(event) => {
          event.preventDefault();
          setDragging(false);
          if (!isStreaming && !isLoading && !hasBackgroundTask)
            void attachments.add(Array.from(event.dataTransfer.files));
        }}
      >
        <input
          ref={fileInput}
          type="file"
          multiple
          className="sr-only"
          aria-label="选择聊天附件"
          accept=".txt,.md,.markdown,.csv,.tsv,.json,.jsonl,.pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx,.epub,.html,.htm,.mhtml,.xmind,.png,.jpg,.jpeg,.gif,.webp"
          onChange={(event) => {
            const files = Array.from(event.target.files || []);
            event.target.value = "";
            void attachments.add(files);
          }}
        />
        {dragging && (
          <p className="mb-2 rounded-lg border border-dashed border-primary p-3 text-center text-sm">
            松开以上传图片或文档
          </p>
        )}
        {attachments.pending.length > 0 && (
          <div className="mb-3 flex flex-wrap gap-2" aria-label="待发送附件">
            {attachments.pending.map((file) => (
              <div
                key={file.key}
                className="flex max-w-full items-center gap-2 rounded-lg border border-border bg-background px-3 py-2 text-xs"
              >
                {file.status === "uploading" ? (
                  <Loader2 className="h-4 w-4 shrink-0 animate-spin" />
                ) : (
                  <FileText className="h-4 w-4 shrink-0" />
                )}
                <span className="max-w-[180px] truncate" title={file.name}>
                  {file.name}
                </span>
                <span
                  className={
                    file.status === "failed" ? "text-destructive" : "text-muted-foreground"
                  }
                >
                  {file.status === "uploading"
                    ? "上传与解析中…"
                    : file.status === "failed"
                      ? file.error || "上传失败"
                      : "已就绪"}
                </span>
                {file.status === "ready" && file.value?.kind === "document" && (
                  <AttachmentPreview file={file.value} />
                )}
                <button
                  type="button"
                  onClick={() => attachments.remove(file.key)}
                  aria-label={`移除 ${file.name}`}
                  className="rounded p-1 hover:bg-accent"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
            ))}
          </div>
        )}
        <div className="relative">
          <Textarea
            ref={textareaRef}
            value={value}
            onChange={(event) => setValue(event.target.value)}
            placeholder="输入你的问题..."
            className="composer-textarea min-h-[44px]"
            rows={1}
            onPaste={(event) => {
              const files = Array.from(event.clipboardData.files);
              if (files.length && !isStreaming && !isLoading && !hasBackgroundTask) {
                event.preventDefault();
                void attachments.add(files);
              }
            }}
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
          <div className="flex items-center gap-2">
            <button
              type="button"
              disabled={
                isStreaming || isLoading || hasBackgroundTask || attachments.pending.length >= 5
              }
              onClick={() => fileInput.current?.click()}
              title="上传图片或文档（也可粘贴、拖放）"
              aria-label="上传聊天附件"
              className="composer-toggle"
            >
              <Paperclip className="h-4 w-4" />
              附件
            </button>
          </div>
          <button
            type="button"
            onClick={handleSubmit}
            disabled={
              isStreaming
                ? cancelRequested
                : !hasContent || uploading || isLoading || hasBackgroundTask
            }
            aria-label={isStreaming ? "停止生成" : "发送消息"}
            className="composer-send"
            data-streaming={isStreaming}
          >
            {isStreaming ? <Square className="h-4 w-4" /> : <ArrowUp className="h-5 w-5" />}
          </button>
        </div>
      </div>
      {!directChat && selectedKnowledgeBaseIds.length === 0 ? (
        <p className="text-xs text-muted-foreground">
          自动路由会按意图匹配知识库，也可在上方手动选库。
        </p>
      ) : null}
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
