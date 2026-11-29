import { useCallback, useEffect, useRef, useState } from "react";
import { Button } from "@/components/ui/button";
import { getRuntimeOverview, getRuntimeHealth, type RuntimeOverview, type RuntimeHealth } from "@/services/settingsService";

const NAMES:Record<string,string>={database:"PostgreSQL",redis:"Redis",messageQueue:"RocketMQ",storage:"对象存储"};
const STATUSES:Record<string,string>={UP:"正常",DOWN:"异常",TIMEOUT:"超时",BUSY:"繁忙",CHECKING:"检查中",NOT_CONFIGURED:"未配置"};
const text=(value:unknown)=>value===null||value===undefined||value===""?"未提供":String(value);
function time(value:string|number|null|undefined) {return value==null?"未提供":new Date(value).toLocaleString();}
function Field({label,value}:{label:string;value:unknown}) {return <div className="min-w-0 py-2"><dt className="text-xs text-muted-foreground">{label}</dt><dd className="mt-1 break-all text-sm">{text(value)}</dd></div>;}
export function SystemRuntimePanel() {
  const [overview,setOverview]=useState<RuntimeOverview|null>(null);const [health,setHealth]=useState<RuntimeHealth|null>(null);
  const [loading,setLoading]=useState(true);const [error,setError]=useState("");const version=useRef(0);
  const load=useCallback(async()=>{
    const current=++version.current;setLoading(true);setError("");
    try {const [info,status]=await Promise.all([getRuntimeOverview(),getRuntimeHealth()]);if(current===version.current){setOverview(info);setHealth(status);}}
    catch(e) {if(current===version.current) setError((e as Error).message || "运行信息读取失败");}
    finally {if(current===version.current) setLoading(false);}
  },[]);
  useEffect(()=>{void load();return()=>{++version.current;};},[load]);
  const database=health?.checks.find(check=>check.name==="database");
  return <section className="rounded-xl border border-border bg-card">
    <div className="flex items-start justify-between gap-4 border-b border-border px-5 py-4"><div><h2 className="font-semibold">系统运行</h2><p className="mt-1 text-xs text-muted-foreground">版本、依赖连接与数据库迁移状态</p></div><Button size="sm" variant="outline" disabled={loading} onClick={()=>void load()}>{loading?"检查中…":"检查连接"}</Button></div>
    <div className="space-y-5 p-5">
      {loading&&!overview?<p role="status" className="text-sm text-muted-foreground">正在读取运行信息…</p>:null}
      {error?<div role="alert" className="rounded-md border border-destructive/30 bg-destructive/5 p-3 text-sm"><p>{error}</p><Button className="mt-2" size="sm" variant="outline" disabled={loading} onClick={()=>void load()}>重试</Button></div>:null}
      {overview?<><dl className="grid gap-x-6 sm:grid-cols-2 xl:grid-cols-4">
        <Field label="应用版本" value={overview.build.version}/><Field label="源码标识" value={overview.build.revision}/><Field label="源码状态" value={overview.build.sourceDirty==="true"?"含未提交改动":overview.build.sourceDirty==="false"?"已提交源码":"未提供"}/><Field label="构建时间" value={time(overview.build.buildTime)}/>
        <Field label="进程启动" value={time(overview.build.startedAt)}/><Field label="Java" value={overview.build.javaVersion}/><Field label="数据库迁移版本" value={database?.details.schemaVersion || (database?.details.schemaState==="UNVERSIONED"?"尚未接管":"暂不可读")}/><Field label="目标迁移版本" value={overview.targetSchemaVersion}/>
      </dl><div className="overflow-x-auto"><table className="w-full min-w-[540px] text-left text-sm"><thead className="border-y border-border text-xs text-muted-foreground"><tr><th className="py-2">服务</th><th>状态</th><th>耗时</th><th>检查时间</th></tr></thead><tbody>{health?.checks.map(check=><tr key={check.name} className="border-b border-border/60"><td className="py-3 font-medium">{NAMES[check.name]||check.name}</td><td className={check.status==="UP"?"text-[var(--success)]":"text-destructive"}>{STATUSES[check.status]||check.status}{check.error?<span className="mt-1 block text-xs text-muted-foreground">{check.error}</span>:null}</td><td>{check.durationMs} ms</td><td className="text-muted-foreground">{time(check.checkedAt)}</td></tr>)}</tbody></table></div>
      {health?.status==="CHECKING"?<p role="status" className="text-sm text-muted-foreground">已有连接检查正在进行，请稍后刷新。下方若有数据，为上次检查结果。</p>:null}
      {health&&health.checks.length>0?<p className="text-xs text-muted-foreground">{health.cached?"缓存结果 · ":""}检查于 {time(health.checkedAt)}；短期缓存为 10 秒。</p>:null}
      <dl className="grid gap-x-6 border-t border-border pt-3 sm:grid-cols-2 xl:grid-cols-3">
        <Field label="数据库主机" value={overview.database.origin}/><Field label="Redis" value={`${overview.redis.host}:${overview.redis.port}`}/><Field label="RocketMQ NameServer" value={overview.messageQueue.origins.join("；")}/>
        <Field label="对象存储类型" value={overview.storage.type}/><Field label="对象存储主机" value={overview.storage.origin}/><Field label="公开资源主机" value={overview.storage.publicOrigin}/>
        <Field label="文档桶（私有）" value={overview.storage.documentBucket}/><Field label="资产桶（公共读）" value={overview.storage.assetBucket}/><Field label="存储区域" value={overview.storage.region}/>
      </dl></>:null}
    </div>
  </section>;
}
