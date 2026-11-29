import { Link } from "react-router-dom";
export function UnavailablePage({name}:{name:string}) {
  return <section className="mx-auto flex max-w-xl flex-col items-start gap-4 rounded-xl border border-border bg-card p-8">
    <span className="rounded-full bg-muted px-3 py-1 text-xs text-muted-foreground">未开放</span>
    <h1 className="text-xl font-semibold">{name}</h1>
    <p className="text-sm leading-7 text-muted-foreground">当前版本尚未接通此模块。知识库管理、意图配置、图谱和知识对话可继续使用。</p>
    <Link className="rounded-md border border-border px-4 py-2 text-sm" to="/admin/dashboard">返回工作台</Link>
  </section>;
}
