import { useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { toast } from "sonner";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Avatar } from "@/components/common/Avatar";
import { PASSWORD_POLICY, passwordError, usernameError, avatarError } from "@/utils/accountValidation";
import { useAuthStore } from "@/stores/authStore";
import { changePassword, updateProfile, uploadAvatar, resetAvatar, updatePreferences } from "@/services/userService";
import { DEFAULT_PREFERENCES, type ThemeMode, type UserPreferences } from "@/types/preferences";

export type AccountSettingsMode="profile"|"password"|"preferences";
export function AccountSettingsDialog({ mode, onClose }: { mode: AccountSettingsMode | null; onClose: () => void }) {
  const { user, fetchCurrentUser, clearSession } = useAuthStore();
  const navigate=useNavigate();
  const [username,setUsername]=useState("");const [avatar,setAvatar]=useState("");
  const [currentPassword,setCurrentPassword]=useState("");const [newPassword,setNewPassword]=useState("");const [confirmPassword,setConfirmPassword]=useState("");
  const [preferences,setPreferences]=useState<UserPreferences>(DEFAULT_PREFERENCES);
  const [file,setFile]=useState<File|null>(null);const [preview,setPreview]=useState("");
  const [saving,setSaving]=useState(false);const [uploading,setUploading]=useState(false);const [error,setError]=useState("");
  const fileInput=useRef<HTMLInputElement>(null);
  const busy=saving||uploading;
  useEffect(()=>{
    setCurrentPassword("");setNewPassword("");setConfirmPassword("");setError("");setFile(null);
    if(!mode) return;
    const current=useAuthStore.getState().user;
    setUsername(current?.username || "");setAvatar(current?.avatar || "");setPreferences(current?.preferences || DEFAULT_PREFERENCES);
  },[mode,user?.userId]);
  useEffect(()=>{
    if(!file) {setPreview("");return;}
    const url=URL.createObjectURL(file);setPreview(url);return()=>URL.revokeObjectURL(url);
  },[file]);
  const refresh=async(token:string|null)=>{if(useAuthStore.getState().token!==token) return false;await fetchCurrentUser();return useAuthStore.getState().token===token;};
  const saveAvatar=async(reset=false)=>{
    if(busy || (!reset&&!file)) return;
    const token=useAuthStore.getState().token;setUploading(true);setError("");
    try {
      const data=reset?await resetAvatar():await uploadAvatar(file!);
      if(!await refresh(token)) return;
      setAvatar(data.avatar || "");setFile(null);if(fileInput.current) fileInput.current.value="";
      toast.success(reset?"已恢复默认头像":"头像已更新");
    } catch(e) {setError((e as Error).message || "头像更新失败");}
    finally {setUploading(false);}
  };
  const submit=async(event:React.FormEvent)=>{
    event.preventDefault();if(busy) return;setError("");
    const validation=mode==="profile"?usernameError(username)||avatarError(avatar):mode==="password"?!currentPassword?"请输入当前密码":passwordError(newPassword)||(newPassword!==confirmPassword?"两次输入的新密码不一致":null):null;
    if(validation) {setError(validation);return;}
    const token=useAuthStore.getState().token;setSaving(true);
    try {
      if(mode==="profile") {
        let image=avatar.trim();
        if(file) {const uploaded=await uploadAvatar(file);if(useAuthStore.getState().token!==token)return;image=uploaded.avatar || "";setAvatar(image);setFile(null);}
        await updateProfile({username:username.trim(),avatar:image});
        if(!await refresh(token)) return;toast.success("个人资料已更新");onClose();
      } else if(mode==="preferences") {
        await updatePreferences(preferences);
        if(!await refresh(token)) return;toast.success("个人偏好已保存");onClose();
      } else {
        await changePassword({currentPassword,newPassword});
        const current=useAuthStore.getState().token;if(current&&current!==token) return;
        clearSession();onClose();navigate("/login",{replace:true});toast.success("密码已修改，请重新登录");
      }
    } catch(e) {setError((e as Error).message || "保存失败，请重试");}
    finally {setSaving(false);}
  };
  const title=mode==="profile"?"个人资料":mode==="password"?"修改密码":"外观与偏好";
  return <Dialog open={mode!==null} onOpenChange={open=>{if(!open&&!busy) onClose();}}><DialogContent className="sm:max-w-md">
    <DialogHeader><DialogTitle>{title}</DialogTitle><DialogDescription>{mode==="profile"?"管理你的公开头像和用户名。":mode==="password"?"修改后，所有设备上的登录将失效。":"偏好保存到当前账号，登录后会自动应用。"}</DialogDescription></DialogHeader>
    <form onSubmit={submit} className="space-y-4">
      {mode==="profile"?<>
        <div className="flex items-center gap-4"><Avatar name={username} src={preview||avatar||undefined} className="h-16 w-16"/><div className="min-w-0 flex-1 space-y-2">
          <Input ref={fileInput} aria-label="选择头像图片" type="file" accept="image/png,image/jpeg,.png,.jpg,.jpeg" disabled={busy} onChange={event=>{
            const next=event.target.files?.[0] || null;
            if(next && (next.size>2*1024*1024 || !/\.(png|jpe?g)$/i.test(next.name))) {setError("请选择不超过 2 MiB 的 PNG 或 JPEG 图片");event.target.value="";setFile(null);return;}
            setError("");setFile(next);
          }}/>
          <div className="flex flex-wrap gap-2"><Button type="button" size="sm" disabled={busy||!file} onClick={()=>void saveAvatar()}>上传头像</Button><Button type="button" size="sm" variant="outline" disabled={busy} onClick={()=>void saveAvatar(true)}>恢复默认</Button></div>
        </div></div>
        <p className="text-xs leading-6 text-muted-foreground">PNG/JPEG，最多 2 MiB。可直接上传，或随资料一起保存；头像会公开展示。</p>
        <p className="text-sm text-muted-foreground">账号角色：{user?.role==="admin"?"管理员":"普通用户"}</p>
        <label className="block space-y-2 text-sm"><span>用户名</span><Input aria-label="用户名" value={username} onChange={e=>setUsername(e.target.value)} required maxLength={64} disabled={busy||user?.username==="admin"} autoComplete="username"/></label>
        <details className="text-sm"><summary className="cursor-pointer text-muted-foreground">使用已有头像地址</summary><Input className="mt-2" aria-label="头像地址" value={avatar} onChange={e=>setAvatar(e.target.value)} maxLength={512} placeholder="https://…，留空使用默认头像" disabled={busy}/></details>
      </>:mode==="preferences"?<>
        <label className="block space-y-2 text-sm"><span>主题</span><select aria-label="主题" className="ui-input w-full" value={preferences.theme} disabled={busy} onChange={e=>setPreferences(p=>({...p,theme:e.target.value as ThemeMode}))}><option value="system">跟随系统</option><option value="light">浅色</option><option value="dark">深色</option></select></label>
        <label className="block space-y-2 text-sm"><span>后台默认每页条数</span><select aria-label="默认每页条数" className="ui-input w-full" value={preferences.pageSize} disabled={busy} onChange={e=>setPreferences(p=>({...p,pageSize:Number(e.target.value) as 10|20|50}))}>{[10,20,50].map(size=><option key={size} value={size}>{size} 条</option>)}</select></label>
      </>:<>
        <p className="text-xs leading-6 text-muted-foreground">{PASSWORD_POLICY}。密码中的空格会保留。</p>
        <label className="block space-y-2 text-sm"><span>当前密码</span><Input aria-label="当前密码" type="password" autoComplete="current-password" value={currentPassword} onChange={e=>setCurrentPassword(e.target.value)} required disabled={busy}/></label>
        <label className="block space-y-2 text-sm"><span>新密码</span><Input aria-label="新密码" type="password" autoComplete="new-password" value={newPassword} onChange={e=>setNewPassword(e.target.value)} required maxLength={128} disabled={busy}/></label>
        <label className="block space-y-2 text-sm"><span>确认新密码</span><Input aria-label="确认新密码" type="password" autoComplete="new-password" value={confirmPassword} onChange={e=>setConfirmPassword(e.target.value)} required maxLength={128} disabled={busy}/></label>
      </>}
      {error?<p role="alert" className="text-sm text-destructive">{error}</p>:null}
      <DialogFooter><Button type="button" variant="outline" disabled={busy} onClick={onClose}>取消</Button><Button type="submit" disabled={busy}>{busy?"保存中…":"保存"}</Button></DialogFooter>
    </form>
  </DialogContent></Dialog>;
}
