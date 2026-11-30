export function safeLoginDestination(value: unknown): string {
  if (typeof value!=="string" || !value.startsWith("/") || value.startsWith("//") || /[\\\u0000- ]/.test(value)) return "/chat";
  const path=value.split(/[?#]/,1)[0];
  return path==="/login" ? "/chat" : value;
}
