import { Input } from "@/components/ui/input";

export const isAdaptiveStrategy = (value?: string) =>
  ["auto", "heading", "heuristic", "recursive"].includes(value ?? "");
export const configString = (value: unknown) =>
  Array.isArray(value) ? JSON.stringify(value) : String(value);
export const adaptiveDefaults = {
  chunkSize: "512",
  overlapSize: "80",
  tokenLimit: "0",
  enableParentChild: "false",
  parentChunkSize: "4096",
  childChunkSize: "384",
  separators: '["\\n\\n","\\n","。"]',
  languages: "[]"
};
export function adaptiveConfig(values: Record<string, unknown>) {
  const raw = { ...adaptiveDefaults, ...values };
  const number = (key: keyof typeof adaptiveDefaults) => {
    const value = raw[key];
    if (value == null || String(value).trim() === "" || !Number.isSafeInteger(Number(value)))
      throw new Error(`${key} 必须为整数`);
    return Number(value);
  };
  const chunkSize = number("chunkSize"),
    overlapSize = number("overlapSize"),
    tokenLimit = number("tokenLimit");
  const parentChunkSize = number("parentChunkSize"),
    childChunkSize = number("childChunkSize");
  if (chunkSize < 1 || chunkSize > 100000 || overlapSize < 0 || overlapSize > 100000)
    throw new Error("块长与重叠最多 100000 字符，实际重叠会限制为有效块长的一半");
  if (tokenLimit < 0 || tokenLimit > 100000) throw new Error("Token 上限必须在 0–100000 之间");
  if (
    parentChunkSize < 1 ||
    parentChunkSize > 100000 ||
    childChunkSize < 1 ||
    childChunkSize > parentChunkSize
  )
    throw new Error("子块必须为正数且不大于父块，父块最多 100000 字符");
  const list = (key: keyof typeof adaptiveDefaults) => {
    let value: unknown;
    try {
      value = typeof raw[key] === "string" ? JSON.parse(raw[key] as string) : raw[key];
    } catch {
      throw new Error(`${key} 必须是 JSON 字符串数组`);
    }
    if (!Array.isArray(value) || value.some((item) => typeof item !== "string"))
      throw new Error(`${key} 必须是字符串数组`);
    return value as string[];
  };
  if (!["true", "false"].includes(String(raw.enableParentChild)))
    throw new Error("父子分块配置无效");
  const separators = list("separators"),
    languages = list("languages");
  if (separators.length > 16 || separators.some((s) => !s.length || s.length > 32))
    throw new Error("分隔符最多 16 项，每项 1–32 字符");
  if (languages.length > 4 || languages.some((s) => !["zh", "en", "de", "mixed"].includes(s)))
    throw new Error("语言仅支持 zh/en/de/mixed");
  return {
    chunkSize,
    overlapSize,
    tokenLimit,
    enableParentChild: String(raw.enableParentChild) === "true",
    parentChunkSize,
    childChunkSize,
    separators,
    languages
  };
}
export function AdaptiveChunkConfig({
  values,
  onChange
}: {
  values: Record<string, unknown>;
  onChange: (key: keyof typeof adaptiveDefaults, value: string) => void;
}) {
  const merged = { ...adaptiveDefaults, ...values };
  return (
    <div className="space-y-3">
      <p className="text-xs text-muted-foreground">
        按标题、章节版式、递归分隔符逐层切分并校验，长度按 Unicode 字符计数。正文保留来源位置。
      </p>
      <div className="grid gap-3 md:grid-cols-3">
        {([
          ["chunkSize", "目标块长（字符）"],
          ["overlapSize", "重叠字符（最多有效块长一半）"],
          ["tokenLimit", "Token 估算上限（0 不限）"]
        ] as const).map(([key, label]) => (
          <label className="space-y-1 text-sm" key={key}>
            {label}
            <Input
              type="number"
              value={String(merged[key])}
              onChange={(e) => onChange(key, e.target.value)}
            />
          </label>
        ))}
      </div>
      <label className="flex gap-2 items-center text-sm">
        <input
          type="checkbox"
          checked={merged.enableParentChild === "true"}
          onChange={(e) => onChange("enableParentChild", String(e.target.checked))}
        />
        父子分块：子块召回，父块提供完整上下文
      </label>
      {merged.enableParentChild === "true" && (
        <div className="grid gap-3 md:grid-cols-2">
          {([
            ["parentChunkSize", "父块字符数"],
            ["childChunkSize", "子块字符数（重叠 20%）"]
          ] as const).map(([key, label]) => (
            <label className="space-y-1 text-sm" key={key}>
              {label}
              <Input
                type="number"
                value={String(merged[key])}
                onChange={(e) => onChange(key, e.target.value)}
              />
            </label>
          ))}
        </div>
      )}
      <details className="text-sm">
        <summary className="cursor-pointer">高级：分隔符与语言</summary>
        <div className="space-y-2 mt-2">
          <label className="block">
            分隔符（JSON 数组）
            <Input
              value={String(merged.separators)}
              onChange={(e) => onChange("separators", e.target.value)}
            />
          </label>
          <label className="block">
            语言（JSON 数组，空数组使用 mixed）
            <Input
              value={String(merged.languages)}
              onChange={(e) => onChange("languages", e.target.value)}
            />
          </label>
        </div>
      </details>
    </div>
  );
}
