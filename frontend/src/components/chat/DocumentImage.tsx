import { useEffect, useState } from "react";
import { api } from "@/services/api";
import { resourcePath } from "@/lib/resource";

/** Only same-application asset URLs receive credentials. Remote images remain ordinary images. */
export function DocumentImage({ src, alt }: { src?: string; alt?: string }) {
  const [url, setUrl] = useState<string>();
  const [failed, setFailed] = useState(false);
  const logicalPath = src ? resourcePath(src) : null;
  const legacy =
    /^\/api\/documind\/knowledge-base\/docs\/[\w-]+\/extractions\/[a-f0-9]{64}\/assets\/[a-f0-9]{64}$/.test(
      src || ""
    );
  const internal = Boolean(logicalPath || legacy);
  useEffect(() => {
    setFailed(false);
    setUrl(undefined);
    if (!internal || !src) return;
    const abort = new AbortController();
    let blobUrl: string | undefined;
    api
      .get<unknown, Blob>(logicalPath || src.slice("/api/documind".length), {
        responseType: "blob",
        signal: abort.signal
      })
      .then((blob) => {
        if (!abort.signal.aborted) {
          blobUrl = URL.createObjectURL(blob);
          setUrl(blobUrl);
        }
      })
      .catch(() => {
        if (!abort.signal.aborted) setFailed(true);
      });
    return () => {
      abort.abort();
      if (blobUrl) URL.revokeObjectURL(blobUrl);
    };
  }, [src, internal, logicalPath]);
  if (failed)
    return <span className="text-xs text-muted-foreground">图片不存在、已过期或无权访问</span>;
  if (internal && !url) return <span className="text-xs text-muted-foreground">图片加载中…</span>;
  return (
    <img
      src={internal ? url : src}
      alt={alt || "文档图片"}
      className="my-3 max-w-full rounded-lg"
      loading="lazy"
      onError={() => setFailed(true)}
    />
  );
}
