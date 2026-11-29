import type { CompletionPayload, MessageDeltaPayload, RagStage, Source, StreamMetaPayload } from "@/types";

export interface StreamHandlers {
  onMeta?: (payload: StreamMetaPayload) => void;
  onMessage?: (payload: MessageDeltaPayload) => void;
  onProgress?: (payload: { stage: RagStage }) => void;
  onSources?: (payload: { sources: Source[] }) => void;
  onFinish?: (payload: CompletionPayload) => void;
  onCancel?: (payload: CompletionPayload) => void;
  onError?: (error: Error) => void;
}

export class StreamRequestError extends Error {
  constructor(message: string, public code?: string, public data?: unknown) {
    super(message);
  }
}

export interface StreamOptions {
  url: string;
  body: { question: string; kbIds: (string | number)[]; requestId: string; conversationId?: string; attachmentIds?: string[]; directChat?: boolean };
  headers?: Record<string, string>;
}

export function createStreamResponse(options: StreamOptions, handlers: StreamHandlers) {
  const controller = new AbortController();
  return {
    cancel: () => controller.abort(),
    start: async () => {
      const response = await fetch(options.url, {
        method: "POST",
        headers: { Accept: "text/event-stream", "Content-Type": "application/json", ...options.headers },
        body: JSON.stringify(options.body),
        signal: controller.signal
      });
      const contentType = response.headers.get("content-type")?.toLowerCase() || "";
      if (!response.ok || !contentType.includes("text/event-stream")) {
        let payload: { message?: string; code?: string; data?: unknown } | undefined;
        if (contentType.includes("json")) {
          payload = await response.json().catch(() => undefined);
        }
        throw new StreamRequestError(payload?.message || payload?.code || `流式请求失败（${response.status}）`, payload?.code, payload?.data);
      }
      if (!response.body) throw new Error("流式响应为空");
      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let buffer = "";
      let eventName = "message";
      let dataLines: string[] = [];
      let terminal = false;
      const dispatch = () => {
        if (!dataLines.length || terminal) {
          eventName = "message";
          dataLines = [];
          return;
        }
        const raw = dataLines.join("\n");
        let payload: unknown;
        try { payload = JSON.parse(raw); } catch { throw new Error("流式响应数据格式错误"); }
        switch (eventName) {
          case "meta": handlers.onMeta?.(payload as StreamMetaPayload); break;
          case "message": handlers.onMessage?.(payload as MessageDeltaPayload); break;
          case "progress": handlers.onProgress?.(payload as { stage: RagStage }); break;
          case "sources": handlers.onSources?.(payload as { sources: Source[] }); break;
          case "finish": terminal = true; handlers.onFinish?.(payload as CompletionPayload); break;
          case "cancel": terminal = true; handlers.onCancel?.(payload as CompletionPayload); break;
          case "error":
            terminal = true;
            handlers.onError?.(new Error(String((payload as { error?: string })?.error || "生成失败")));
            break;
        }
        eventName = "message";
        dataLines = [];
      };
      const processLine = (line: string) => {
        if (!line) dispatch();
        else if (line.startsWith("event:")) eventName = line.slice(6).trim();
        else if (line.startsWith("data:")) dataLines.push(line.slice(5).replace(/^ /, ""));
      };
      try {
        while (!terminal) {
          const { value, done } = await reader.read();
          buffer += decoder.decode(value, { stream: !done });
          const lines = buffer.split(/\r\n|\n|\r(?!$)/);
          buffer = lines.pop() ?? "";
          for (const line of lines) {
            processLine(line);
            if (terminal) break;
          }
          if (done) {
            if (buffer) processLine(buffer.replace(/\r$/, ""));
            dispatch();
            break;
          }
        }
        if (!terminal) throw new Error("连接已结束，但未收到生成终态");
      } finally {
        await reader.cancel().catch(() => undefined);
      }
    }
  };
}
