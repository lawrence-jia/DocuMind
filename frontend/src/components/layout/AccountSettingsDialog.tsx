import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { toast } from "sonner";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { useAuthStore } from "@/stores/authStore";
import { changePassword, updateProfile } from "@/services/userService";

/** 普通用户也能使用的个人入口，沿用管理端改密交互和现有 API。 */
export function AccountSettingsDialog({ mode, onClose }: { mode: "profile" | "password" | null; onClose: () => void }) {
  const { user, fetchCurrentUser, logout } = useAuthStore();
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [avatar, setAvatar] = useState("");
  const [currentPassword, setCurrentPassword] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    if (!mode) return;
    setUsername(user?.username || ""); setAvatar(user?.avatar || "");
    setCurrentPassword(""); setNewPassword(""); setConfirmPassword(""); setError("");
  }, [mode, user?.username, user?.avatar]);
  const submit = async (event: React.FormEvent) => {
    event.preventDefault(); if (saving) return;
    setError("");
    if (mode === "password" && (!currentPassword || !newPassword || newPassword !== confirmPassword)) {
      setError("请填写当前密码，并确保两次新密码一致"); return;
    }
    setSaving(true);
    try {
      if (mode === "profile") {
        await updateProfile({ username: username.trim(), avatar: avatar.trim() });
        await fetchCurrentUser(); toast.success("个人资料已更新"); onClose();
      } else {
        await changePassword({ currentPassword, newPassword });
        await logout(); onClose(); navigate("/login", { replace: true });
        toast.success("密码已修改，请重新登录");
      }
    } catch (e) { setError((e as Error).message || "保存失败，请重试"); }
    finally { setSaving(false); }
  };
  return <Dialog open={mode !== null} onOpenChange={open => { if (!open && !saving) onClose(); }}>
    <DialogContent className="sm:max-w-md">
      <DialogHeader><DialogTitle>{mode === "profile" ? "个人资料" : "修改密码"}</DialogTitle>
        <DialogDescription>{mode === "profile" ? "管理你的用户名和头像，角色由管理员分配。" : "修改后，所有设备上的登录将失效。"}</DialogDescription>
      </DialogHeader>
      <form onSubmit={submit} className="space-y-4">
        {mode === "profile" ? <>
          <p className="text-sm text-muted-foreground">账号角色：{user?.role === "admin" ? "管理员" : "普通用户"}</p>
          <label className="block space-y-2 text-sm"><span>用户名</span><Input aria-label="用户名" value={username} onChange={e => setUsername(e.target.value)} required maxLength={64} disabled={saving || user?.username === "admin"} autoComplete="username" /></label>
          <label className="block space-y-2 text-sm"><span>头像地址</span><Input aria-label="头像地址" value={avatar} onChange={e => setAvatar(e.target.value)} maxLength={512} placeholder="https://…，留空使用默认头像" disabled={saving} /></label>
        </> : <>
          <label className="block space-y-2 text-sm"><span>当前密码</span><Input aria-label="当前密码" type="password" autoComplete="current-password" value={currentPassword} onChange={e => setCurrentPassword(e.target.value)} required disabled={saving} /></label>
          <label className="block space-y-2 text-sm"><span>新密码</span><Input aria-label="新密码" type="password" autoComplete="new-password" value={newPassword} onChange={e => setNewPassword(e.target.value)} required maxLength={128} disabled={saving} /></label>
          <label className="block space-y-2 text-sm"><span>确认新密码</span><Input aria-label="确认新密码" type="password" autoComplete="new-password" value={confirmPassword} onChange={e => setConfirmPassword(e.target.value)} required maxLength={128} disabled={saving} /></label>
        </>}
        {error ? <p role="alert" className="text-sm text-rose-600">{error}</p> : null}
        <DialogFooter><Button type="button" variant="outline" disabled={saving} onClick={onClose}>取消</Button><Button type="submit" disabled={saving}>{saving ? "保存中…" : "保存"}</Button></DialogFooter>
      </form>
    </DialogContent>
  </Dialog>;
}
