"""Prepare document extraction results for the DocuMind Java service.

The vendored parsers own format conversion and PDF page classification. This
adapter owns local OCR and the transport; it never calls a chunker or an LLM.
Offsets remain Unicode code-point offsets, matching upstream source_blocks.
"""
import base64
import csv
import hashlib
import importlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile

sys.path.insert(0, str(Path(__file__).parent / "vendor"))

FORMATS = {
    "pdf": ("pdf_parser", "PDFParser"),
    "docx": ("docx_parser", "DocxParser"),
    "xlsx": ("excel_parser", "ExcelParser"),
    "xls": ("excel_parser", "ExcelParser"),
    "pptx": ("markitdown_parser", "MarkitdownParser"),
    "ppt": ("markitdown_parser", "MarkitdownParser"),
    "doc": ("docx_parser", "DocxParser"),
    "html": ("html_parser", "HTMLParser"),
    "htm": ("html_parser", "HTMLParser"),
    "mhtml": ("mhtml_parser", "MHTMLParser"),
    "epub": ("epub_parser", "EPUBParser"),
    "xmind": ("xmind_parser", "XMindParser"),
}
TEXT_FORMATS = {"txt", "md", "markdown", "csv", "json"}
IMAGE_FORMATS = {"png", "jpg", "jpeg", "gif", "bmp", "tiff", "webp"}
MAX_FILE_BYTES = int(os.getenv("MAX_FILE_SIZE_MB", "50")) * 1024 * 1024
MAX_ASSET_BYTES = int(os.getenv("DOCREADER_MAX_ASSET_MB", "32")) * 1024 * 1024
MAX_CHARS = int(os.getenv("DOCREADER_MAX_CHARS", "2000000"))
MAX_PAGES = int(os.getenv("DOCREADER_MAX_PAGES", "500"))


def engine_catalog():
    # Availability is a real dependency check, not just a configured endpoint.
    from docreader.parser.excel_convert import find_soffice
    formats = set(FORMATS) | TEXT_FORMATS | IMAGE_FORMATS
    if not find_soffice():
        formats -= {"doc", "ppt"}
    langs = []
    if shutil.which("tesseract"):
        result = subprocess.run(["tesseract", "--list-langs"], capture_output=True, text=True, timeout=5)
        langs = result.stdout.splitlines()[1:] if result.returncode == 0 else []
    return {"engines": [
        {"name": "builtin", "description": "通用文档解析", "file_types": sorted(formats),
         "available": True, "ocr": bool(langs), "ocr_languages": langs},
        {"name": "markitdown", "description": "MarkItDown 格式转换", "file_types": ["docx", "xlsx", "xls", "pptx", "html", "epub"],
         "available": importlib.util.find_spec("markitdown") is not None, "ocr": bool(langs), "ocr_languages": langs},
    ]}


def preflight(data, file_type):
    if not data or len(data) > MAX_FILE_BYTES:
        raise ValueError("文件为空或超过解析服务文件上限")
    if zipfile.is_zipfile(io.BytesIO(data)):
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            infos = archive.infolist()
            size = sum(i.file_size for i in infos)
            if len(infos) > 10000 or size > 200 * 1024 * 1024 or size > max(len(data), 1) * 1000:
                raise ValueError("文档解压后超过资源上限")
    if file_type == "pdf":
        import pypdfium2
        with pypdfium2.PdfDocument(data) as pdf:
            if len(pdf) > MAX_PAGES:
                raise ValueError(f"PDF 超过 {MAX_PAGES} 页上限")


def ocr_image(data, language):
    return ocr_image_layout(data, language)[0]

def ocr_image_layout(data, language):
    from PIL import Image
    with Image.open(io.BytesIO(data)) as image:
        if image.width * image.height > 16_000_000:
            raise ValueError("OCR 图片超过 1600 万像素")
        # Normalizing also makes GIF/TIFF input independent of Tesseract codecs.
        normalized = io.BytesIO()
        image.convert("RGB").save(normalized, format="PNG")
    if not re.fullmatch(r"[A-Za-z0-9_+/\-]{1,100}", language):
        raise ValueError("OCR 语言配置无效")
    if not shutil.which("tesseract"):
        raise ValueError("OCR 不可用：请安装 Tesseract 及所需语言包")
    result = subprocess.run(
        ["tesseract", "stdin", "stdout", "-l", language, "tsv"],
        input=normalized.getvalue(), capture_output=True,
        timeout=int(os.getenv("DOCREADER_OCR_TIMEOUT_SECONDS", "60")),
    )
    if result.returncode:
        raise ValueError("OCR 失败：请检查 Tesseract 语言包和图片内容")
    import csv
    rows = csv.DictReader(io.StringIO(result.stdout.decode("utf-8")), delimiter="\t")
    lines = {}
    for row in rows:
        word = row.get("text", "").strip()
        if row.get("level") != "5" or not word:
            continue
        key = (row["page_num"], row["block_num"], row["par_num"], row["line_num"])
        box = [int(row["left"]), int(row["top"]), int(row["left"]) + int(row["width"]), int(row["top"]) + int(row["height"])]
        if key not in lines:
            lines[key] = {"words": [], "bbox": box}
        line = lines[key]; line["words"].append(word)
        prior = line["bbox"]
        line["bbox"] = [min(prior[0],box[0]),min(prior[1],box[1]),max(prior[2],box[2]),max(prior[3],box[3])]
    text, regions = [], []
    for line in lines.values():
        quote = " ".join(line["words"]); text.append(quote)
        x0,y0,x1,y1 = line["bbox"]
        regions.append({"quote":quote,"bbox":[x0/image.width,y0/image.height,x1/image.width,y1/image.height],"mapping":"exact","bbox_origin":"top_left","coordinate_system":"normalized"})
    return "\n".join(text), regions


def _simple_document(data, file_type, filename):
    from docreader.models.document import Document
    if file_type in IMAGE_FORMATS:
        from PIL import Image
        with Image.open(io.BytesIO(data)) as image:
            image.verify()
        ref = "images/original." + file_type
        return Document(content=f"![原图]({ref})", images={ref: base64.b64encode(data).decode()},
                        metadata={"image_source_types": json.dumps({ref: "original_image"})})
    if file_type in {"md", "markdown"}:
        from docreader.parser.markdown_parser import MarkdownParser
        return MarkdownParser(file_name=filename, file_type=file_type).parse(data)
    from charset_normalizer import from_bytes
    decoded = from_bytes(data).best()
    if decoded is None:
        raise ValueError("无法识别文本编码")
    text = str(decoded).replace("\x00", "").lstrip("\ufeff")
    if file_type == "json":
        text = json.dumps(json.loads(text), ensure_ascii=False, indent=2)
    if file_type == "csv":
        rows = list(csv.reader(io.StringIO(text)))
        parts, blocks, position = [], [], 0
        for number, row in enumerate(rows, 1):
            line = " | ".join(value.replace("\n", " ") for value in row) + "\n"
            parts.append(line)
            blocks.append({"start": position, "end": position + len(line), "locator": {"type": "csv", "row": number, "mapping": "exact"}})
            position += len(line)
        return Document(content="".join(parts), source_blocks=blocks)
    return Document(content=text)


def attach_spreadsheet_images(document, data):
    """Keep floating XLSX images and their cell anchors beside the extracted rows."""
    import openpyxl
    workbook = openpyxl.load_workbook(io.BytesIO(data), data_only=True)
    additions = []
    try:
        for sheet_number, sheet in enumerate(workbook.worksheets):
            for number, image in enumerate(sheet._images):
                anchor = getattr(image.anchor, "_from", None)
                row = anchor.row + 1 if anchor else 1
                column = anchor.col + 1 if anchor else 1
                rows = [b for b in document.source_blocks if b["locator"].get("sheet") == sheet.title]
                before = [b for b in rows if b["locator"].get("row_start", 0) <= row]
                position = before[-1]["end"] if before else (rows[0]["start"] if rows else len(document.content))
                ref = f"images/sheet_{sheet_number}_{number}.{image.format}"
                document.images[ref] = base64.b64encode(image._data()).decode()
                additions.append((position, f"\n![工作表图片]({ref})\n", {"type": "sheet", "sheet": sheet.title,
                    "row_start": row, "row_end": row, "column_start": column, "mapping": "anchor"}))
    finally:
        workbook.close()
    additions.sort(key=lambda item: item[0])
    if not additions:
        return
    original = document.content
    parts, cursor, delta = [], 0, 0
    blocks = []
    for block in document.source_blocks:
        blocks.append({**block,
            "start": block["start"] + sum(len(s) for p, s, _ in additions if p <= block["start"]),
            "end": block["end"] + sum(len(s) for p, s, _ in additions if p < block["end"])})
    for position, markup, locator in additions:
        parts.extend([original[cursor:position], markup])
        blocks.append({"start": position + delta, "end": position + delta + len(markup), "locator": locator})
        cursor = position
        delta += len(markup)
    parts.append(original[cursor:])
    document.content = "".join(parts)
    document.source_blocks = sorted(blocks, key=lambda item: item["start"])


def extract(request, data=None):
    if data is None:
        data = base64.b64decode(request.get("file_content", ""), validate=True)
    file_type = request.get("file_type", "").lower().lstrip(".")
    filename = Path(request.get("file_name", "document")).name
    config = request.get("config") or {}
    engine = config.get("parser_engine") or "builtin"
    options = config.get("parser_engine_overrides") or {}
    policy = options.get("ocr_mode", "auto")
    if policy not in {"auto", "always", "off"}:
        raise ValueError("OCR 模式必须为 auto、always 或 off")
    preflight(data, file_type)
    if file_type == "pdf" and "render_page" in options:
        import pypdfium2 as pdfium
        document = pdfium.PdfDocument(data)
        try:
            number = int(options["render_page"])
            if not 1 <= number <= len(document):
                raise ValueError("PDF 页码超出范围")
            page = document[number - 1]
            try:
                width,height = page.get_size(); scale = min(2.0,(16_000_000/(width*height))**0.5)
                bitmap = page.render(scale=scale)
                try:
                    output=io.BytesIO();bitmap.to_pil().convert("RGB").save(output,format="JPEG",quality=90)
                    raw=output.getvalue(); ref=f"images/page_{number}.jpg"
                    return {"markdown_content":f"![page]({ref})","image_refs":[{"id":hashlib.sha256(raw).hexdigest(),"original_ref":ref,"mime_type":"image/jpeg","image_data":base64.b64encode(raw).decode(),"ocr_text":"","source_type":"preview"}],"source_blocks":[],"metadata":{"page":number}}
                finally: bitmap.close()
            finally: page.close()
        finally: document.close()
    if file_type == "doc":
        import tempfile
        from docreader.parser.excel_convert import find_soffice
        soffice = find_soffice()
        if not soffice:
            raise ValueError("旧版 Word 需要 LibreOffice，请安装转换组件或上传 DOCX")
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "source.doc"
            source.write_bytes(data)
            completed = subprocess.run([soffice, "--headless", "-env:UserInstallation=" + (Path(directory)/"profile").as_uri(),
                "--convert-to", "docx", "--outdir", directory, str(source)], capture_output=True, timeout=120)
            target = source.with_suffix(".docx")
            if completed.returncode or not target.exists():
                raise ValueError("旧版 Word 转换失败")
            data = target.read_bytes()
            preflight(data, "docx")
        file_type = "docx"
    if engine == "builtin" and file_type in TEXT_FORMATS | IMAGE_FORMATS:
        document = _simple_document(data, file_type, filename)
    else:
        if engine == "markitdown":
            if file_type not in {"docx", "xlsx", "xls", "pptx", "html", "epub"}:
                raise ValueError("MarkItDown 不支持此格式；PDF 请使用原生逐页解析")
            module, name = "markitdown_parser", "MarkitdownParser"
        elif engine == "builtin" and file_type in FORMATS:
            module, name = FORMATS[file_type]
        else:
            raise ValueError("未知解析器或不支持的文件格式")
        parser_class = getattr(importlib.import_module("docreader.parser." + module), name)
        document = parser_class(file_name=filename, file_type=file_type,
            pdf_force_scanned=policy == "always", xlsx_first_row_as_header=options.get("xlsx_first_row_as_header", "false")).parse(data)

    if engine == "builtin" and file_type == "xlsx":
        attach_spreadsheet_images(document, data)

    original = document.content.replace("\x00", "")
    image_sources = document.metadata.get("image_source_types", {})
    if isinstance(image_sources, str):
        image_sources = json.loads(image_sources)
    assets, edits, total_bytes, ocr_count = [], [], 0, 0
    read_images = policy != "off" and options.get("defer_ocr") != "true"
    if read_images and document.images and not shutil.which("tesseract"):
        if policy == "always" or file_type in IMAGE_FORMATS or "scanned_pdf" in image_sources.values():
            raise ValueError("此文件需要 OCR，请安装 Tesseract 和相应语言包，或上传含可复制正文的文档")
        read_images = False
        document.metadata["ocr_skipped_reason"] = "tesseract_unavailable"
    recognized_regions = {}
    for ref, encoded in document.images.items():
        raw = base64.b64decode(encoded, validate=True)
        from PIL import Image
        with Image.open(io.BytesIO(raw)) as image:
            if image.width * image.height > 16_000_000:
                raise ValueError("提取图片超过 1600 万像素")
            if image.format not in {"JPEG", "PNG", "GIF", "WEBP"}:
                normalized = io.BytesIO()
                image.convert("RGB").save(normalized, format="PNG")
                raw = normalized.getvalue()
                encoded = base64.b64encode(raw).decode()
        total_bytes += len(raw)
        if total_bytes > MAX_ASSET_BYTES or len(assets) >= 500:
            raise ValueError("提取的图片资产超过资源上限")
        source = image_sources.get(ref, "embedded_image")
        ocr_text = ""
        if read_images:
            ocr_text, regions = ocr_image_layout(raw, options.get("ocr_language", "chi_sim+eng"))
            recognized_regions[ref] = regions
            ocr_count += 1
            if source == "scanned_pdf" and not ocr_text:
                raise ValueError(f"扫描页或图片未识别到文字：{Path(ref).name}，请检查清晰度或 OCR 语言")
        with Image.open(io.BytesIO(raw)) as image:
            mime = Image.MIME.get(image.format, "application/octet-stream")
        asset_id = hashlib.sha256(raw).hexdigest()
        assets.append({"id": asset_id, "original_ref": ref, "mime_type": mime,
                       "image_data": encoded, "ocr_text": ocr_text, "source_type": source})
        if ocr_text:
            # Append verbatim OCR to every occurrence. Source ranges are remapped below.
            patterns = [
                re.compile(r"!\[[^\n]*?\]\(\s*<?" + re.escape(ref) + r">?(?:[ \t]+(?:\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'|\([^\n)]*\)))?[ \t]*\)"),
                re.compile(r"<img\b[^>]*\bsrc\s*=\s*['\"]" + re.escape(ref) + r"['\"][^>]*>", re.IGNORECASE),
            ]
            for pattern in patterns:
                for match in pattern.finditer(original):
                    edits.append((match.end(), "\n\n" + ocr_text + "\n"))
    edits.sort(key=lambda item: item[0])
    markdown, cursor = [], 0
    for position, addition in edits:
        markdown.extend([original[cursor:position], addition])
        cursor = position
    markdown.append(original[cursor:])
    markdown = "".join(markdown)
    if not markdown.strip() or len(markdown) > MAX_CHARS:
        raise ValueError("未提取到正文，或提取正文超过字符上限")
    blocks = []
    for block in document.source_blocks:
        start, end = block["start"], block["end"]
        blocks.append({**block, "start": start + sum(len(s) for p, s in edits if p <= start),
                       "end": end + sum(len(s) for p, s in edits if p <= end)})
    for ref, regions in recognized_regions.items():
        for region in regions:
            occurrences = list(re.finditer(re.escape(region["quote"]), markdown))
            # Only uniquely aligned quotes receive exact boxes; ambiguous repeats keep page-level anchors.
            if len(occurrences) != 1:
                continue
            match = occurrences[0]
            parent = next((block["locator"] for block in blocks if block["start"] <= match.start() < block["end"]), {})
            blocks.append({"start":match.start(),"end":match.end(),"locator":{**parent,**region}})
    blocks.sort(key=lambda block: (block["start"], block["end"]))
    return {"markdown_content": markdown, "image_refs": assets, "source_blocks": blocks,
            "metadata": {**document.metadata, "engine": engine, "ocr_image_count": ocr_count,
                         "ocr_mode": policy, "ocr_deferred": options.get("defer_ocr") == "true", "offset_unit": "unicode_codepoint"}}
