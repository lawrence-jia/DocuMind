import type { Source } from "@/types";

export interface SourceDocument {
  key: string;
  name: string;
  fileType: string | null;
  sources: Source[];
}

export function groupSources(sources: Source[]): SourceDocument[] {
  const documents = new Map<string, SourceDocument>();
  for (const source of sources) {
    const key = JSON.stringify([String(source.kbId ?? ""), String(source.docId ?? "")]);
    const document = documents.get(key);
    if (document) {
      document.sources.push(source);
      if (!document.fileType && source.fileType?.trim()) document.fileType = source.fileType.trim();
      if (source.docName?.trim() && document.name === fallbackName(source)) document.name = source.docName.trim();
    } else {
      documents.set(key, {
        key,
        name: source.docName?.trim() || fallbackName(source),
        fileType: source.fileType?.trim() || null,
        sources: [source]
      });
    }
  }
  return [...documents.values()];
}

function fallbackName(source: Source): string {
  return source.docId == null || String(source.docId).trim() === "" ? "未命名文档" : `文档 ${source.docId}`;
}

export function sourceExcerpt(source: Source, limit = 110): string {
  const text = (source.snippet || "").replace(/\s+/g, " ").trim();
  const characters = Array.from(text);
  return characters.length > limit ? `${characters.slice(0, limit).join("")}…` : text;
}
