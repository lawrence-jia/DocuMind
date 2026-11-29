export const PASSWORD_POLICY = "新密码须为 8～64 个字符，且 UTF-8 长度不超过 72 字节";
export function passwordError(value: string): string | null {
  const length = Array.from(value).length;
  return !value.trim() || length<8 || length>64 || new TextEncoder().encode(value).length>72 ? PASSWORD_POLICY : null;
}
export function usernameError(value: string): string | null {
  const name=value.trim();
  return !name || name.length>64 ? "用户名须为 1～64 个字符" : null;
}
export function avatarError(value: string): string | null {
  const text=value.trim(); if (!text) return null;
  try {
    const url=new URL(text);
    if (text.length>512 || !["http:","https:"].includes(url.protocol) || !url.hostname || url.username || url.password) throw new Error();
    return null;
  } catch { return "头像须为不含账号凭据、最多 512 字符的 HTTP(S) 地址"; }
}
