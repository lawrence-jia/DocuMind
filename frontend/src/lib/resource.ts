import { api } from "@/services/api";

export const RESOURCE_REFERENCE = /^resource:\/\/([A-Za-z0-9_-]{22})$/;
export function resourcePath(reference: string): string | null {
  const handle = RESOURCE_REFERENCE.exec(reference)?.[1];
  return handle ? `/resources/${handle}/content` : null;
}
export async function resourceBlob(reference: string, signal?: AbortSignal) {
  const path = resourcePath(reference);
  if (!path) throw new Error("资源引用无效");
  return api.get<unknown, Blob>(path, { responseType: "blob", signal });
}
export async function downloadResource(reference: string, name: string) {
  const blob = await resourceBlob(reference);
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
