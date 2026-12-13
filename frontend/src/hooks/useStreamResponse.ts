import type {
  CompletionPayload,
  MessageDeltaPayload,
  RagStage,
  Source,
  StreamMetaPayload,
  StreamSnapshotPayload
} from "@/types";

export interface StreamHandlers {
  onMeta?: (payload: StreamMetaPayload) => void;
  onReplaced?: () => void;
  onSnapshot?: (payload: StreamSnapshotPayload) => void;
  onMessage?: (payload: MessageDeltaPayload) => void;
  onProgress?: (payload: { stage: RagStage }) => void;
  onSources?: (payload: { sources: Source[] }) => void;
  onFinish?: (payload: CompletionPayload) => void;
  onCancel?: (payload: CompletionPayload) => void;
  onError?: (error: Error) => void;
}

export class StreamRequestError extends Error {
  constructor(
    message: string,
    public code?: string,
    public status?: number,
    public data?: unknown
  ) {
    super(message);
  }
}

export interface StreamReconnectOptions {
  getResumeUrl: () => string | null;
  maxRetries?: number;
  delaysMs?: number[];
}

export interface StreamOptions {
  url: string;
  method?: "POST" | "GET";
  body?: {
    question: string;
    kbIds: (string | number)[];
    requestId: string;
    conversationId?: string;
    attachmentIds?: string[];
    directChat?: boolean;
  };
  headers?: Record<string, string>;
  reconnect?: StreamReconnectOptions;
}

const DEFAULT_RECONNECT_DELAYS_MS = [1000, 2000, 4000, 8000, 16000];

function sleepAbortable(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException("Aborted", "AbortError"));
      return;
    }
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      reject(new DOMException("Aborted", "AbortError"));
    };
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && error.name === "AbortError")
  );
}

export function createStreamResponse(options: StreamOptions, handlers: StreamHandlers) {
  const controller = new AbortController();
  const runOnce = async (url: string, method: "POST" | "GET"): Promise<boolean> => {
    const response = await fetch(url, {
      method,
      headers: {
        Accept: "text/event-stream",
        ...(method === "POST" ? { "Content-Type": "application/json" } : {}),
        ...options.headers
      },
      ...(method === "POST" && options.body ? { body: JSON.stringify(options.body) } : {}),
      signal: controller.signal
    });
    const contentType = response.headers.get("content-type")?.toLowerCase() || "";
    if (!response.ok || !contentType.includes("text/event-stream")) {
      let payload: { message?: string; code?: string; data?: unknown } | undefined;
      if (contentType.includes("json")) {
        payload = await response.json().catch(() => undefined);
      }
      throw new StreamRequestError(
        payload?.message || payload?.code || `流式请求失败（${response.status}）`,
        payload?.code,
        response.status,
        payload?.data
      );
    }
    if (!response.body) throw new Error("流式响应为空");
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    let eventName = "message";
    let dataLines: string[] = [];
    let terminal = false;
    // A new GET starts a fresh sequence space. Persisted snapshots may restart at 1.
    let lastSequence = -1;
    const dispatch = () => {
      if (!dataLines.length || terminal) {
        eventName = "message";
        dataLines = [];
        return;
      }
      const raw = dataLines.join("\n");
      let payload: unknown;
      try {
        payload = JSON.parse(raw);
      } catch {
        throw new Error("流式响应数据格式错误");
      }
      switch (eventName) {
        case "meta":
          handlers.onMeta?.(payload as StreamMetaPayload);
          break;
        case "replaced":
          terminal = true;
          handlers.onReplaced?.();
          break;
        case "snapshot": {
          const snapshot = payload as StreamSnapshotPayload;
          if (snapshot.sequence < lastSequence) break;
          lastSequence = snapshot.sequence;
          handlers.onSnapshot?.(snapshot);
          break;
        }
        case "message": {
          const message = payload as MessageDeltaPayload;
          if (typeof message.sequence === "number") {
            if (message.sequence <= lastSequence) break;
            lastSequence = message.sequence;
          }
          handlers.onMessage?.(message);
          break;
        }
        case "progress":
          handlers.onProgress?.(payload as { stage: RagStage });
          break;
        case "sources":
          handlers.onSources?.(payload as { sources: Source[] });
          break;
        case "finish":
          terminal = true;
          handlers.onFinish?.(payload as CompletionPayload);
          break;
        case "cancel":
          terminal = true;
          handlers.onCancel?.(payload as CompletionPayload);
          break;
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
      return true;
    } finally {
      await reader.cancel().catch(() => undefined);
    }
  };

  return {
    cancel: () => controller.abort(),
    start: async () => {
      const reconnect = options.reconnect;
      const delays = reconnect?.delaysMs ?? DEFAULT_RECONNECT_DELAYS_MS;
      const maxRetries = reconnect?.maxRetries ?? delays.length;
      let url = options.url;
      let method: "POST" | "GET" = options.method ?? "POST";
      let attempt = 0;
      for (;;) {
        try {
          await runOnce(url, method);
          return;
        } catch (error) {
          if (isAbortError(error) || controller.signal.aborted) {
            throw error;
          }
          if (error instanceof StreamRequestError && (error.status ?? 0) < 500) {
            throw error;
          }
          const resumeUrl = reconnect?.getResumeUrl();
          if (!resumeUrl || attempt >= maxRetries) {
            throw error;
          }
          const delay = delays[Math.min(attempt, delays.length - 1)] ?? 1000;
          attempt++;
          await sleepAbortable(delay, controller.signal);
          url = resumeUrl;
          method = "GET";
        }
      }
    }
  };
}
