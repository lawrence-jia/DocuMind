import type { User } from "@/types";

const TOKEN_KEY = "documind_token";
const USER_KEY = "documind_user";
const THEME_KEY = "documind_theme";
type Location = "localStorage" | "sessionStorage";
function read(where: Location, key: string): string | null {
  try { return window[where].getItem(key); } catch { return null; }
}
function write(where: Location, key: string, value: string): boolean {
  try { window[where].setItem(key, value); return true; } catch { return false; }
}
function remove(where: Location, key: string) {
  try { window[where].removeItem(key); } catch { /* 浏览器禁用存储时仍能完成内存态退出。 */ }
}
let memoryToken: string | null = null;
let memoryUser: User | null = null;
let memoryRemember = false;
function activeLocation(): Location {
  return read("sessionStorage", TOKEN_KEY) ? "sessionStorage" : read("localStorage", TOKEN_KEY) ? "localStorage" : memoryRemember ? "localStorage" : "sessionStorage";
}

export const storage = {
  getToken(): string | null { return read("sessionStorage",TOKEN_KEY) || read("localStorage",TOKEN_KEY) || memoryToken; },
  setToken(token: string, remember = true) {
    storage.clearAuth();
    memoryToken = token; memoryRemember = remember;
    write(remember ? "localStorage" : "sessionStorage", TOKEN_KEY, token);
  },
  clearToken() {
    memoryToken = null;
    remove("localStorage", TOKEN_KEY); remove("sessionStorage", TOKEN_KEY);
  },
  getUser(): User | null {
    if (!storage.getToken()) return null;
    const raw = read(activeLocation(),USER_KEY);
    if (!raw) return memoryUser;
    try { return JSON.parse(raw) as User; } catch { return null; }
  },
  setUser(user: User) {
    memoryUser=user;
    write(activeLocation(),USER_KEY,JSON.stringify(user));
  },
  clearUser() { memoryUser=null; remove("localStorage",USER_KEY); remove("sessionStorage",USER_KEY); },
  clearAuth() { storage.clearToken(); storage.clearUser(); },
  isRemembered(): boolean { return Boolean(read("localStorage",TOKEN_KEY)) || (Boolean(memoryToken) && memoryRemember); },
  getTheme(): string | null { return read("localStorage",THEME_KEY); },
  setTheme(theme: string) { write("localStorage",THEME_KEY,theme); }
};

export function isAuthStorageKey(key: string | null) { return key===null || key===TOKEN_KEY || key===USER_KEY; }
export function getPersistentToken() { return read("localStorage",TOKEN_KEY); }
export function getSessionToken() { return read("sessionStorage",TOKEN_KEY); }
