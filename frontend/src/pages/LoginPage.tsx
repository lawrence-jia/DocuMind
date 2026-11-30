import * as React from "react";
import { ArrowRight, Eye, EyeOff, Lock, User } from "lucide-react";
import { useLocation, useNavigate } from "react-router-dom";

import { BrandMark } from "@/components/common/BrandMark";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Checkbox } from "@/components/ui/checkbox";
import { safeLoginDestination } from "@/utils/authRedirect";
import { useThemeStore } from "@/stores/themeStore";
import type { ThemeMode } from "@/types/preferences";
import { useAuthStore } from "@/stores/authStore";

export function LoginPage() {
  const { mode, setTheme } = useThemeStore();
  const navigate = useNavigate();
  const location = useLocation();
  const { login, isLoading } = useAuthStore();
  const [showPassword, setShowPassword] = React.useState(false);
  const [remember, setRemember] = React.useState(true);
  const [form, setForm] = React.useState({ username: "", password: "" });
  const [error, setError] = React.useState<string | null>(null);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setError(null);
    if (!form.username.trim() || !form.password.trim()) {
      setError("请输入用户名和密码。");
      return;
    }
    try {
      await login(form.username.trim(), form.password, remember);
      navigate(safeLoginDestination((location.state as { from?: unknown } | null)?.from), { replace: true });
    } catch (err) {
      setError((err as Error).message || "登录失败，请稍后重试。");
    }
  };

  return (
    <main className="login-page grid h-dvh overflow-y-auto bg-background lg:grid-cols-[1.05fr_1fr]">
      <select aria-label="外观" className="fixed right-4 top-4 z-30 rounded-md border border-border bg-card px-2 py-1 text-xs" value={mode} onChange={e=>setTheme(e.target.value as ThemeMode)}><option value="system">跟随系统</option><option value="light">浅色</option><option value="dark">深色</option></select>
      <section className="relative hidden flex-col justify-between overflow-hidden border-r border-border/70 bg-secondary p-12 lg:flex xl:p-16">
        <div className="flex items-center gap-3">
          <BrandMark className="h-10 w-10" />
          <span className="text-xl font-semibold tracking-tight">DocuMind</span>
        </div>
        <div className="relative z-10 my-16 max-w-[520px]">
          <div className="login-book" aria-hidden="true">
            <div className="login-book__page login-book__page--left">
              <i />
              <i />
              <i />
              <i />
            </div>
            <div className="login-book__page login-book__page--right">
              <i />
              <i />
              <i />
            </div>
          </div>
          <h1 className="mt-12 font-display text-[44px] leading-[1.4] tracking-tight xl:text-[52px]">
            让知识，
            <br />
            成为你的思考伙伴。
          </h1>
          <p className="mt-6 max-w-[36ch] text-[15px] leading-8 text-muted-foreground">
            从散落的文档到有据可依的答案。
            <br />
            整理知识，连接线索，开启更深入的对话。
          </p>
        </div>
        <p className="text-xs text-muted-foreground">一处知识空间，无限思考可能。</p>
      </section>
      <section className="flex min-h-full flex-col px-6 py-8 sm:px-12">
        <div className="flex items-center gap-2.5 lg:hidden">
          <BrandMark />
          <span className="text-lg font-semibold tracking-tight">DocuMind</span>
        </div>
        <div className="mx-auto flex w-full max-w-[360px] flex-1 flex-col justify-center py-12">
          <div className="mb-9">
            <BrandMark className="mb-6 hidden h-12 w-12 lg:block" />
            <h2 className="text-[28px] font-semibold tracking-tight">欢迎回来</h2>
            <p className="mt-2 text-sm text-muted-foreground">登录 DocuMind，继续你的知识探索。</p>
          </div>
          <form className="space-y-5" onSubmit={handleSubmit}>
            <div className="space-y-2">
              <label htmlFor="login-username" className="text-[13px] font-medium">
                用户名
              </label>
              <div className="relative">
                <User className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
                <Input
                  id="login-username"
                  placeholder="请输入用户名"
                  value={form.username}
                  onChange={(event) =>
                    setForm((prev) => ({ ...prev, username: event.target.value }))
                  }
                  className="h-12 pl-10"
                  autoComplete="username"
                />
              </div>
            </div>
            <div className="space-y-2">
              <label htmlFor="login-password" className="text-[13px] font-medium">
                密码
              </label>
              <div className="relative">
                <Lock className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
                <Input
                  id="login-password"
                  type={showPassword ? "text" : "password"}
                  placeholder="请输入密码"
                  value={form.password}
                  onChange={(event) =>
                    setForm((prev) => ({ ...prev, password: event.target.value }))
                  }
                  className="h-12 pl-10 pr-12"
                  autoComplete="current-password"
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((prev) => !prev)}
                  className="absolute right-2 top-1/2 flex h-9 w-9 -translate-y-1/2 items-center justify-center rounded-md text-muted-foreground hover:bg-muted"
                  aria-label={showPassword ? "隐藏密码" : "显示密码"}
                  aria-pressed={showPassword}
                >
                  {showPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
                </button>
              </div>
            </div>
            <div className="flex items-center justify-between gap-3 text-xs text-muted-foreground">
              <label className="flex cursor-pointer items-center gap-2">
                <Checkbox
                  checked={remember}
                  onCheckedChange={(value) => setRemember(Boolean(value))}
                />
                记住我
              </label>
              <span>账号由管理员初始化</span>
            </div>
            {error ? (
              <p
                role="alert"
                className="rounded-lg border border-red-200 bg-red-50 px-3 py-2.5 text-sm text-destructive"
              >
                {error}
              </p>
            ) : null}
            <Button type="submit" className="h-12 w-full justify-between px-5" disabled={isLoading}>
              {isLoading ? "正在登录..." : "登录工作台"}
              <ArrowRight className="h-4 w-4" />
            </Button>
          </form>
          <p className="mt-8 text-center text-xs leading-6 text-muted-foreground">
            你的文档，你的知识，你的答案。
          </p>
        </div>
        <p className="text-center text-[11px] text-muted-foreground">DocuMind 知识工作台</p>
      </section>
    </main>
  );
}
