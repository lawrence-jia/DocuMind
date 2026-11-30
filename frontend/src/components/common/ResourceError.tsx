import { Button } from "@/components/ui/button";
export function ResourceError({message,onRetry,stale=false}:{message:string;onRetry:()=>void;stale?:boolean}) {
  if(!message) return null;
  return <div role="alert" className="mb-4 flex flex-wrap items-center justify-between gap-3 rounded-lg border border-destructive/30 bg-destructive/5 p-4 text-sm">
    <div><p className="font-medium">{message}</p>{stale?<p className="mt-1 text-xs text-muted-foreground">下方保留上次成功的数据。</p>:null}</div>
    <Button type="button" size="sm" variant="outline" onClick={onRetry}>重试</Button>
  </div>;
}
