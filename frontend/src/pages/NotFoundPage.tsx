import { Link } from "react-router-dom";

import { Button } from "@/components/ui/button";

export function NotFoundPage() {
  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="max-w-md p-8 text-center">
        <p className="mb-6 text-7xl font-light tracking-tight text-brand-300">404</p>
        <h1 className="text-2xl font-semibold">这页知识还未找到</h1>
        <p className="mt-2 text-sm text-muted-foreground">页面可能已移动，或链接不正确。回到对话继续探索。</p>
        <Button asChild className="mt-6">
          <Link to="/chat">返回聊天</Link>
        </Button>
      </div>
    </div>
  );
}
