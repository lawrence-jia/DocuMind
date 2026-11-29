import { create } from "zustand";
import { toast } from "sonner";
import type { User } from "@/types";
import { getCurrentUser, login as loginRequest, logout as logoutRequest } from "@/services/authService";
import { setAuthToken } from "@/services/api";
import { ApiError, onAuthEvent } from "@/services/authEvents";
import { useChatStore } from "@/stores/chatStore";
import { useThemeStore } from "@/stores/themeStore";
import { storage, getPersistentToken, getSessionToken, isAuthStorageKey } from "@/utils/storage";

interface AuthState {
  user: User | null;
  token: string | null;
  isAuthenticated: boolean;
  isLoading: boolean;
  initialized: boolean;
  checking: boolean;
  authError: string | null;
  login: (username: string, password: string, remember?: boolean) => Promise<void>;
  logout: () => Promise<void>;
  clearSession: () => void;
  checkAuth: () => Promise<void>;
  fetchCurrentUser: () => Promise<void>;
}
let sessionVersion = 0;
function clearChat() {
  useChatStore.getState().disposeChat();
  useChatStore.setState({ sessions: [], sessionsLoaded: false, isCreatingNew: false });
}
function changedSession() { return new Error("登录状态已变化，请重试"); }
function applyPreferences(user: User) { if(user.preferences) useThemeStore.getState().setTheme(user.preferences.theme); }

export const useAuthStore = create<AuthState>((set, get) => ({
  user: null, token: storage.getToken(), isAuthenticated: false, isLoading: false,
  initialized: !storage.getToken(), checking: false, authError: null,
  clearSession: () => {
    ++sessionVersion;
    storage.clearAuth(); setAuthToken(null); clearChat();
    set({ user:null,token:null,isAuthenticated:false,isLoading:false,initialized:true,checking:false,authError:null });
  },
  login: async (username, password, remember = true) => {
    const version = ++sessionVersion;
    set({ isLoading:true,authError:null });
    try {
      const data=await loginRequest(username,password);
      if (version!==sessionVersion) throw changedSession();
      const user: User={ ...data, username:data.username || username };
      storage.setToken(user.token,remember); storage.setUser(user); setAuthToken(user.token); clearChat();
      set({ user,token:user.token,isAuthenticated:true,initialized:true,checking:false });
      applyPreferences(user);
      toast.success("登录成功");
    } finally { if (version===sessionVersion) set({ isLoading:false }); }
  },
  logout: async () => {
    const token=get().token;
    get().clearSession();
    const version=sessionVersion;
    try {
      if (token) await logoutRequest(token);
      if (version===sessionVersion) toast.success("已退出登录");
    } catch (error) {
      if (version!==sessionVersion) return;
      if (error instanceof ApiError && error.status===401) toast.success("已退出登录");
      else toast.warning("本机已退出，服务端注销未确认");
    }
  },
  checkAuth: async () => {
    const token=storage.getToken();
    if (!token) { get().clearSession(); return; }
    const version=++sessionVersion;
    setAuthToken(token);
    set({ token,user:null,isAuthenticated:false,initialized:false,checking:true,authError:null });
    try {
      const data=await getCurrentUser();
      if (version!==sessionVersion || storage.getToken()!==token) return;
      const user={ ...data,token };
      storage.setUser(user);
      set({ user,token,isAuthenticated:true,authError:null });
      applyPreferences(user);
    } catch (error) {
      if (version!==sessionVersion) return;
      if (error instanceof ApiError && error.status===401) get().clearSession();
      else set({ authError:(error as Error).message || "无法验证登录状态，请检查网络后重试",isAuthenticated:false });
    } finally { if (version===sessionVersion) set({ initialized:true,checking:false }); }
  },
  fetchCurrentUser: async () => {
    const token=get().token;
    if (!token) throw changedSession();
    const version=sessionVersion;
    const data=await getCurrentUser();
    if (version!==sessionVersion || get().token!==token || !get().isAuthenticated) throw changedSession();
    const user={ ...data,token }; storage.setUser(user); set({ user }); applyPreferences(user);
  }
}));

let syncingRole = false;
onAuthEvent(event => {
  const state=useAuthStore.getState();
  // 旧会话请求的迟到 401 不能注销已经切换的新账号。
  if (!event.token || event.token!==state.token) return;
  if (event.kind==="expired") state.clearSession();
  else if (state.isAuthenticated && !syncingRole) {
    syncingRole=true;
    void state.fetchCurrentUser().catch(() => undefined).finally(() => { syncingRole=false; });
  }
});
let synchronizationStarted=false;
export function initializeAuthSynchronization() {
  if (synchronizationStarted || typeof window==="undefined") return;
  synchronizationStarted=true;
  window.addEventListener("storage", event => {
    if (event.storageArea!==window.localStorage || !isAuthStorageKey(event.key) || getSessionToken()) return;
    const token=getPersistentToken();
    if (token===useAuthStore.getState().token) return;
    if (!token) useAuthStore.getState().clearSession();
    else void useAuthStore.getState().checkAuth();
  });
}
