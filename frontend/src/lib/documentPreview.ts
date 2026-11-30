/** 保留源文件所有格式字符；识别 BOM，不把错误编码静默替换成乱码。 */
export function decodeDocumentText(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  const encoding = bytes[0] === 0xff && bytes[1] === 0xfe ? "utf-16le"
    : bytes[0] === 0xfe && bytes[1] === 0xff ? "utf-16be" : "utf-8";
  try { return new TextDecoder(encoding, { fatal: true }).decode(bytes); }
  catch { throw new Error("原文件编码不受支持，请转为 UTF-8 后上传或下载查看"); }
}

/** 主动内容不能生成应用同源的文档 Blob；SVG/HTML 仅允许下载。 */
export function sourcePreviewMime(type?: string | null): string | null {
  switch (type?.toLowerCase()) {
    case "pdf": return "application/pdf";
    case "png": return "image/png";
    case "gif": return "image/gif";
    case "webp": return "image/webp";
    case "bmp": return "image/bmp";
    case "jpg": case "jpeg": return "image/jpeg";
    default: return null;
  }
}
