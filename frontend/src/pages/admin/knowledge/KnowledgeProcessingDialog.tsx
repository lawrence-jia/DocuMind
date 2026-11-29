import { useEffect, useState } from "react";
import { api } from "@/services/api";
import { getSystemSettings, type ChatModelCandidate } from "@/services/settingsService";
import type { KnowledgeBase } from "@/services/knowledgeService";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription
} from "@/components/ui/dialog";
import { MarkdownRenderer } from "@/components/chat/MarkdownRenderer";
import { getErrorMessage } from "@/utils/error";

type Options = {
  summary?: boolean;
  questions?: boolean;
  autoTag?: boolean;
  graph?: boolean;
  wiki?: boolean;
  modelId?: string;
};
type Page = {
  id: string;
  title: string;
  content: string;
  revision: number;
  sources: Array<{ docId: string; docName: string }>;
};
export function KnowledgeProcessingDialog({
  kb,
  onClose,
  onSaved
}: {
  kb: KnowledgeBase | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [options, setOptions] = useState<Options>({});
  const [vector, setVector] = useState(true);
  const [keyword, setKeyword] = useState(true);
  const [models, setModels] = useState<ChatModelCandidate[]>([]);
  const [pages, setPages] = useState<Page[]>([]);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (!kb) return;
    setError("");
    setPages([]);
    setVector(kb.vectorEnabled !== false);
    setKeyword(kb.keywordEnabled !== false);
    try {
      setOptions(JSON.parse(kb.enrichmentConfig || "{}"));
    } catch {
      setOptions({});
    }
    let active = true;
    void Promise.all([
      getSystemSettings(),
      api.get<unknown, Page[]>(`/knowledge-base/${kb.id}/wiki`)
    ])
      .then(([settings, data]) => {
        if (active) {
          setModels(settings.ai.chat.candidates.filter((m) => m.enabled !== false));
          setPages(data);
        }
      })
      .catch((e) => {
        if (active) setError(getErrorMessage(e, "加载处理配置失败"));
      });
    return () => {
      active = false;
    };
  }, [kb]);
  const save = async () => {
    if (!kb) return;
    setBusy(true);
    setError("");
    try {
      await api.put(`/knowledge-base/${kb.id}`, {
        vectorEnabled: vector,
        keywordEnabled: keyword,
        enrichmentConfig: JSON.stringify(options)
      });
      onSaved();
      onClose();
    } catch (e) {
      setError(getErrorMessage(e, "保存失败"));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog
      open={!!kb}
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-h-[85vh] max-w-3xl overflow-auto">
        <DialogHeader>
          <DialogTitle>{kb?.name} · 文档处理</DialogTitle>
          <DialogDescription>
            配置对下次导入或重新解析生效；增强任务结束后文档才会显示已完成。
          </DialogDescription>
        </DialogHeader>
        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}
        <div className="flex gap-6 text-sm">
          <label>
            <input type="checkbox" checked={vector} onChange={(e) => setVector(e.target.checked)} />{" "}
            向量检索
          </label>
          <label>
            <input
              type="checkbox"
              checked={keyword}
              onChange={(e) => setKeyword(e.target.checked)}
            />{" "}
            全文检索
          </label>
        </div>
        <div className="grid grid-cols-2 gap-3 text-sm">
          {(
            [
              ["summary", "摘要与文档画像"],
              ["questions", "问题生成"],
              ["autoTag", "自动标签"],
              ["graph", "实体关系图谱"],
              ["wiki", "知识库 Wiki"]
            ] as const
          ).map(([key, label]) => (
            <label key={key}>
              <input
                type="checkbox"
                checked={options[key] === true}
                onChange={(e) => setOptions((v) => ({ ...v, [key]: e.target.checked }))}
              />{" "}
              {label}
            </label>
          ))}
        </div>
        <label className="text-sm">
          增强任务模型
          <select
            aria-label="增强任务模型"
            className="ml-3 rounded border bg-background p-2"
            value={options.modelId || ""}
            onChange={(e) => setOptions((v) => ({ ...v, modelId: e.target.value }))}
          >
            <option value="">选择已配置模型</option>
            {models.map((m) => (
              <option key={m.id} value={m.id}>
                {m.model || m.id}
              </option>
            ))}
          </select>
        </label>
        <Button
          disabled={
            busy ||
            (Object.entries(options).some(([k, v]) => k !== "modelId" && v === true) &&
              !options.modelId)
          }
          onClick={() => void save()}
        >
          保存配置
        </Button>
        <div className="space-y-5 border-t pt-4">
          <h3 className="font-medium">Wiki 页面</h3>
          {pages.length === 0 && (
            <p className="text-sm text-muted-foreground">
              暂无页面。开启 Wiki 后，后续导入的文档会自动融合到这里。
            </p>
          )}
          {pages.map((page) => (
            <article key={page.id} className="space-y-2 rounded border p-4">
              <h4 className="font-medium">
                {page.title} · v{page.revision}
              </h4>
              <MarkdownRenderer content={page.content} />
              <p className="text-xs text-muted-foreground">
                来源：{page.sources?.map((s) => s.docName).join("、")}
              </p>
            </article>
          ))}
        </div>
      </DialogContent>
    </Dialog>
  );
}
