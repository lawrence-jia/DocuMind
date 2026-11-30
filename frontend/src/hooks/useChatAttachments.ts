import { useCallback, useEffect, useRef, useState } from "react";
import { toast } from "sonner";
import { uploadChatAttachment, removeChatAttachment } from "@/services/chatService";
import type { ChatAttachment } from "@/types";
export interface PendingAttachment {
  key: string;
  name: string;
  status: "uploading" | "ready" | "failed";
  value?: ChatAttachment;
  error?: string;
}
export function useChatAttachments(session: string | null) {
  const [pending, update] = useState<PendingAttachment[]>([]);
  const items = useRef<PendingAttachment[]>([]);
  const aborts = useRef(new Map<string, AbortController>());
  const generation = useRef(0);
  const replace = useCallback((next: PendingAttachment[]) => {
    items.current = next;
    update(next);
  }, []);
  const clear = useCallback(() => {
    replace([]);
  }, [replace]);
  const invalidate = useCallback(() => {
    ++generation.current;
    aborts.current.forEach((controller) => controller.abort());
    aborts.current.clear();
  }, []);
  useEffect(() => {
    invalidate();
    const previous = items.current;
    replace([]);
    previous.forEach((item) => {
      if (item.value) void removeChatAttachment(item.value.id).catch(() => {});
    });
    return invalidate;
  }, [session, replace, invalidate]);
  const add = useCallback(
    async (files: File[]) => {
      const capacity = 5 - items.current.length;
      if (files.length > capacity) toast.error("每次最多上传 5 个附件");
      const accepted = files.slice(0, Math.max(0, capacity));
      const selected = accepted.map((file) => ({ file, key: crypto.randomUUID() }));
      replace([
        ...items.current,
        ...selected.map(({ file, key }) => ({ key, name: file.name, status: "uploading" as const }))
      ]);
      const revision = generation.current;
      await Promise.all(
        selected.map(async ({ file, key }) => {
          const controller = new AbortController();
          aborts.current.set(key, controller);
          try {
            if (file.size > 50 * 1024 * 1024) throw new Error("附件不能超过 50 MB");
            const value = await uploadChatAttachment(file, controller.signal);
            if (
              revision !== generation.current ||
              !items.current.some((item) => item.key === key)
            ) {
              void removeChatAttachment(value.id).catch(() => {});
              return;
            }
            replace(
              items.current.map((item) =>
                item.key === key
                  ? {
                      ...item,
                      value,
                      status: value.status === "ready" ? "ready" : "failed",
                      error: value.errorMessage || undefined
                    }
                  : item
              )
            );
          } catch (failure) {
            if (!controller.signal.aborted && revision === generation.current)
              replace(
                items.current.map((item) =>
                  item.key === key
                    ? {
                        ...item,
                        status: "failed",
                        error: (failure as Error).message || "附件上传失败"
                      }
                    : item
                )
              );
          } finally {
            aborts.current.delete(key);
          }
        })
      );
    },
    [replace]
  );
  const remove = useCallback(
    (key: string) => {
      const item = items.current.find((entry) => entry.key === key);
      aborts.current.get(key)?.abort();
      aborts.current.delete(key);
      replace(items.current.filter((entry) => entry.key !== key));
      if (item?.value) void removeChatAttachment(item.value.id).catch(() => {});
    },
    [replace]
  );
  const revision = () => generation.current;
  const restore = useCallback(
    (previous: PendingAttachment[], expected: number) => {
      if (generation.current === expected && !items.current.length) replace(previous);
    },
    [replace]
  );
  return { pending, add, remove, clear, restore, revision };
}
