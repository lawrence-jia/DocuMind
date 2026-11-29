export interface AuthEvent { kind: "expired" | "forbidden"; token: string | null }
const listeners = new Set<(event: AuthEvent) => void>();

/** API 只发布认证事件，不反向导入 store，避免循环依赖。 */
export function onAuthEvent(listener: (event: AuthEvent) => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}
export function publishAuthEvent(event: AuthEvent) { listeners.forEach(listener => listener(event)); }

export class ApiError extends Error {
  constructor(message: string, public readonly status: number, public readonly code?: string) {
    super(message);
    this.name = "ApiError";
  }
}
