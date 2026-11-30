import { useState } from "react";
import { api } from "@/services/api";
import { Button } from "@/components/ui/button";
import { getErrorMessage } from "@/utils/error";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";

type Slice = {
  content: string;
  start: number;
  end: number;
  contextHeader: string;
  contextBody?: string;
  parentIndex: number;
  sourceLocators: Record<string, unknown>[];
};
type Preview = {
  children: Slice[];
  parents: Slice[];
  childCount: number;
  parentCount: number;
  diagnostics?: {
    selectedTier: string;
    tierChain: string[];
    rejected: { tier: string; reason: string }[];
    profile?: Record<string, unknown>;
  };
};
export function ChunkPreviewPanel({ docId }: { docId: string | number }) {
  const [preview, setPreview] = useState<Preview | null>(null);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const load = async () => {
    setBusy(true);
    setError("");
    try {
      setPreview(
        await api.post<unknown, Preview>(`/knowledge-base/docs/${docId}/chunk-preview`, {})
      );
    } catch (e) {
      setError(getErrorMessage(e, "预览失败"));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="space-y-3">
      <div className="flex items-center gap-3">
        <Button type="button" variant="outline" disabled={busy} onClick={() => void load()}>
          {busy ? "生成中…" : "生成分块预览"}
        </Button>
        <span className="text-xs text-muted-foreground">
          使用文档已保存的配置，不写入分块或调用模型。
        </span>
      </div>
      {error && (
        <p role="alert" className="text-sm text-destructive">
          {error}
        </p>
      )}
      {preview && (
        <>
          <p className="text-sm">
            {preview.childCount} 个检索块 · {preview.parentCount} 个父块 · 实际策略：
            {preview.diagnostics?.selectedTier ?? "历史策略"}
          </p>
          {preview.diagnostics && (
            <details className="text-xs">
              <summary>查看策略选择与文档画像</summary>
              <pre className="overflow-auto whitespace-pre-wrap p-2">
                {JSON.stringify(preview.diagnostics, null, 2)}
              </pre>
            </details>
          )}
          {preview.children.map((slice, i) => (
            <div className="rounded-md border p-3 space-y-2" key={i}>
              <div className="text-xs text-muted-foreground">
                文本块 {i + 1} · 字符 [{slice.start}, {slice.end})
                {slice.parentIndex >= 0 ? ` · 父块 ${slice.parentIndex + 1}` : ""} ·{" "}
                {slice.sourceLocators.length} 处来源
                {slice.contextBody && " · 含补充表头，坐标对应原文"}
              </div>
              {slice.contextHeader && (
                <pre className="text-xs whitespace-pre-wrap bg-muted p-2">
                  {slice.contextHeader}
                </pre>
              )}
              <MarkdownRenderer content={slice.contextBody || slice.content} />
            </div>
          ))}
          {preview.childCount > preview.children.length && (
            <p className="text-xs text-muted-foreground">展示前 {preview.children.length} 个块。</p>
          )}
          {preview.parents.length > 0 && (
            <details>
              <summary className="text-sm">查看父块（只保存，不入向量索引）</summary>
              {preview.parents.map((p, i) => (
                <pre
                  className="whitespace-pre-wrap text-xs p-3 border rounded mt-2"
                  key={i}
                >{`父块 ${i + 1} [${p.start},${p.end})\n${p.contextBody || p.content}`}</pre>
              ))}
            </details>
          )}
        </>
      )}
    </div>
  );
}
