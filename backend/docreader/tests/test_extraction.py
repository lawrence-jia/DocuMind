import base64
import io
import zipfile

import pytest
from PIL import Image, ImageDraw, ImageFont
from reportlab.lib.utils import ImageReader
from reportlab.pdfgen import canvas
from pipeline import extract, preflight


def request(data, file_type, **options):
    return {"file_name": "sample." + file_type, "file_type": file_type,
            "file_content": base64.b64encode(data).decode(),
            "config": {"parser_engine": "builtin", "parser_engine_overrides": options}}


def scan_image(text="SCANNED INVOICE TOTAL 12345"):
    image = Image.new("RGB", (1600, 650), "white")
    # Use a font packaged on Linux and the macOS test host.
    import os
    candidates = ["/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", "/System/Library/Fonts/Supplemental/Arial.ttf"]
    font = ImageFont.truetype(next(p for p in candidates if os.path.exists(p)), 60)
    ImageDraw.Draw(image).text((40, 180), text, font=font, fill="black")
    return image


def pdf(scanned=True):
    result = io.BytesIO()
    writer = canvas.Canvas(result)
    writer.drawString(40, 750, "NATIVE ORDER NUMBER 789")
    writer.showPage()
    if scanned:
        writer.drawImage(ImageReader(scan_image()), 0, 250, width=595, height=242)
        writer.showPage()
    writer.save()
    return result.getvalue()


def test_optional_ocr_without_tesseract(monkeypatch):
    monkeypatch.setenv("PATH", "")
    image = io.BytesIO()
    Image.new("RGB", (20, 20), "white").save(image, format="PNG")
    encoded = base64.b64encode(image.getvalue()).decode()
    data = f"正文\n\n![配图](data:image/png;base64,{encoded})".encode()
    result = extract(request(data, "md"))
    assert "正文" in result["markdown_content"]
    assert result["image_refs"][0]["ocr_text"] == ""
    assert result["metadata"]["ocr_skipped_reason"] == "tesseract_unavailable"
    assert "789" in extract(request(pdf(False), "pdf"))["markdown_content"]
    for payload in (request(data, "md", ocr_mode="always"), request(image.getvalue(), "png"), request(pdf(), "pdf")):
        with pytest.raises(ValueError, match="Tesseract"):
            extract(payload)


def test_mixed_pdf_preserves_native_and_ocr_content_with_exact_pages():
    result = extract(request(pdf(), "pdf", ocr_language="eng"))
    text = result["markdown_content"]
    assert "NATIVE ORDER NUMBER 789" in text
    assert "12345" in text
    assert result["metadata"]["scanned_page_count"] == 1
    assert result["metadata"]["ocr_image_count"] == 1
    pages = {b["locator"]["page"]: text[b["start"]:b["end"]] for b in result["source_blocks"]}
    assert "789" in pages[1]
    assert "12345" in pages[2]
    assert result["image_refs"][0]["source_type"] == "scanned_pdf"


def test_native_pdf_avoids_unnecessary_ocr_and_force_mode_renders_all_pages():
    native = extract(request(pdf(False), "pdf"))
    assert native["metadata"]["ocr_image_count"] == 0
    forced = extract(request(pdf(False), "pdf", ocr_mode="always", ocr_language="eng"))
    assert forced["metadata"]["ocr_image_count"] == 1
    assert "789" in forced["markdown_content"]


def test_uploaded_image_is_actually_recognized_not_just_a_placeholder():
    data = io.BytesIO()
    scan_image().save(data, format="PNG")
    result = extract(request(data.getvalue(), "png", ocr_language="eng"))
    assert "12345" in result["markdown_content"]
    assert result["image_refs"][0]["ocr_text"]


def test_word_paragraph_table_and_embedded_image_survive_in_order():
    from docx import Document
    document = Document()
    document.add_heading("Policy title", 1)
    document.add_paragraph("Before table")
    table = document.add_table(rows=2, cols=2)
    table.cell(0, 0).text = "Code"
    table.cell(0, 1).text = "Amount"
    table.cell(1, 0).text = "00123"
    table.cell(1, 1).text = "12345"
    document.add_paragraph("After table")
    image = io.BytesIO(); scan_image().save(image, format="PNG"); image.seek(0)
    document.add_picture(image)
    data = io.BytesIO(); document.save(data)
    result = extract(request(data.getvalue(), "docx", ocr_mode="off"))
    text = result["markdown_content"]
    assert text.index("Before table") < text.index("00123") < text.index("After table")
    assert "12345" in text
    assert result["image_refs"]


def test_excel_keeps_leading_zeros_missing_value_words_sheets_and_rows():
    import openpyxl
    workbook = openpyxl.Workbook()
    workbook.active.title = "Orders"
    workbook.active.append(["ID", "Status"])
    workbook.active.append(["00123", "N/A"])
    workbook.create_sheet("Other").append(["00045", "NULL"])
    data = io.BytesIO(); workbook.save(data)
    result = extract(request(data.getvalue(), "xlsx"))
    assert "00123" in result["markdown_content"]
    assert "N/A" in result["markdown_content"]
    assert "NULL" in result["markdown_content"]
    locators = [b["locator"] for b in result["source_blocks"]]
    assert any(l["sheet"] == "Orders" and l["row_start"] == 2 for l in locators)
    assert any(l["sheet"] == "Other" for l in locators)


def test_unsupported_engine_corrupt_input_and_expansion_fail_explicitly():
    r = request(b"hello", "txt"); r["config"]["parser_engine"] = "unknown"
    with pytest.raises(ValueError): extract(r)
    with pytest.raises(Exception): extract(request(b"broken PDF", "pdf"))
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("large.xml", b"0" * 10_000_000)
    with pytest.raises(ValueError, match="解压"):
        preflight(data.getvalue(), "docx")


def test_grpc_upload_contract_uses_real_worker_and_reports_errors(monkeypatch):
    monkeypatch.setenv("DOCREADER_ALLOW_INSECURE", "1")
    import asyncio
    import grpc
    from grpc_server import create_server
    from proto import docreader_pb2 as pb, docreader_pb2_grpc as rpc

    async def verify():
        server, port = await create_server()
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                client = rpc.DocReaderStub(channel)
                engines = await client.ListEngines(pb.ListEnginesRequest())
                assert [e.name for e in engines.engines] == ["builtin"]
                assert engines.engines[0].description == "通用文档解析"
                monkeypatch.delenv("DOCREADER_BUILD_REVISION", raising=False)
                info = await client.GetInfo(pb.GetInfoRequest())
                assert info.version == "documind-2" and not info.commit_id
                monkeypatch.setenv("DOCREADER_BUILD_REVISION", "test-build")
                info = await client.GetInfo(pb.GetInfoRequest())
                assert info.commit_id == "test-build"

                async def upload(data, kind):
                    yield pb.UploadFrame(header=pb.ReadRequest(file_name="sample." + kind, file_type=kind))
                    for start in range(0, len(data), 65536):
                        yield pb.UploadFrame(data=data[start:start+65536])

                frames = [frame async for frame in client.ReadUpload(upload("中文😀 hello".encode(), "txt"))]
                assert "中文😀 hello" in frames[0].meta.markdown_content
                invalid = [frame async for frame in client.ReadUpload(upload(b"bad", "pdf"))]
                assert invalid[0].meta.error and not invalid[0].meta.markdown_content
                frames = [frame async for frame in client.ReadUpload(upload(pdf(), "pdf"))]
                assert "789" in frames[0].meta.markdown_content and "12345" in frames[0].meta.markdown_content
                assert frames[0].meta.image_count == len(frames) - 1 == 1
                assert frames[1].image.image_data
                async def url_header():
                    yield pb.UploadFrame(header=pb.ReadRequest(url="http://localhost/private"))

                with pytest.raises(grpc.aio.AioRpcError) as error:
                    async for _ in client.ReadUpload(url_header()):
                        pass
                assert error.value.code() == grpc.StatusCode.INVALID_ARGUMENT
        finally:
            await server.stop(0)
    asyncio.run(verify())


def test_chinese_image_ocr_with_default_language():
    from pathlib import Path
    font_path = next((p for p in ["/System/Library/Fonts/STHeiti Medium.ttc", "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc"] if Path(p).exists()), None)
    if not font_path:
        pytest.skip("No Chinese fixture font on this host")
    image = Image.new("RGB", (1400, 500), "white")
    ImageDraw.Draw(image).text((60,150), "采购金额 12345", font=ImageFont.truetype(font_path,90), fill="black")
    data = io.BytesIO(); image.save(data,format="PNG")
    result = extract(request(data.getvalue(),"png"))
    assert "采购" in result["markdown_content"] and "12345" in result["markdown_content"]


def test_markdown_inline_image_becomes_asset_but_code_example_stays_verbatim():
    image = io.BytesIO(); scan_image().save(image,format="PNG")
    encoded = base64.b64encode(image.getvalue()).decode()
    raw = f"# 标题\n\n![扫描](data:image/png;base64,{encoded} \"扫描原图\")\n\n```md\n![example](data:image/png;base64,YWJj)\n```"
    result = extract(request(raw.encode(),"md",ocr_language="eng"))
    assert result["image_refs"]
    assert "data:image/png;base64,YWJj" in result["markdown_content"]
    assert encoded not in result["markdown_content"]
    assert "12345" in result["markdown_content"]


def test_spreadsheet_embedded_image_has_cell_locator_and_ocr_text():
    import openpyxl
    from openpyxl.drawing.image import Image as SpreadsheetImage
    workbook = openpyxl.Workbook()
    workbook.active.title = "Orders"
    workbook.active.append(["Order", "123"])
    data = io.BytesIO(); scan_image().save(data,format="PNG"); data.seek(0)
    workbook.active.add_image(SpreadsheetImage(data),"B2")
    source = io.BytesIO(); workbook.save(source)
    result = extract(request(source.getvalue(),"xlsx",ocr_language="eng"))
    assert "12345" in result["markdown_content"]
    assert len(result["image_refs"]) == 1
    image_block = next(b for b in result["source_blocks"] if b["locator"].get("mapping") == "anchor")
    assert image_block["locator"]["sheet"] == "Orders"
    assert image_block["locator"]["row_start"] == 2
    assert "12345" in result["markdown_content"][image_block["start"]:image_block["end"]]


def test_grpc_cancellation_kills_the_owned_parser_process(monkeypatch):
    monkeypatch.setenv("DOCREADER_ALLOW_INSECURE", "1")
    import asyncio
    import grpc
    import grpc_server
    from proto import docreader_pb2 as pb, docreader_pb2_grpc as rpc

    async def verify():
        original = asyncio.create_subprocess_exec
        spawned = []

        async def delayed(*args, **kwargs):
            child = await original(args[0], "-c", "import time; time.sleep(30)", **kwargs)
            spawned.append(child)
            return child

        monkeypatch.setattr(grpc_server.asyncio, "create_subprocess_exec", delayed)
        server, port = await grpc_server.create_server()
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                async def frames():
                    yield pb.UploadFrame(header=pb.ReadRequest(file_name="slow.txt", file_type="txt"))
                    yield pb.UploadFrame(data=b"slow conversion")
                call = rpc.DocReaderStub(channel).ReadUpload(frames())
                for _ in range(100):
                    if spawned:
                        break
                    await asyncio.sleep(.01)
                assert spawned
                call.cancel()
                for _ in range(100):
                    if spawned[0].returncode is not None:
                        break
                    await asyncio.sleep(.01)
                assert spawned[0].returncode is not None
        finally:
            await server.stop(0)
    asyncio.run(verify())


def test_knowledge_deferred_ocr_preserves_force_scan_and_measured_ocr_boxes():
    result = extract(request(pdf(False), "pdf", ocr_mode="always", defer_ocr="true", ocr_language="eng"))
    assert result["metadata"]["scanned_page_count"] == 1
    assert result["metadata"]["ocr_image_count"] == 0
    assert "789" not in result["markdown_content"]
    assert result["metadata"]["ocr_deferred"] is True
    image = result["image_refs"][0]
    measured = extract(request(base64.b64decode(image["image_data"]), "jpg", ocr_mode="always", ocr_language="eng"))
    boxes = [block for block in measured["source_blocks"] if "bbox" in block["locator"]]
    assert boxes
    assert any("789" in block["locator"]["quote"] for block in boxes)
    for block in boxes:
        assert all(0 <= value <= 1 for value in block["locator"]["bbox"])
        assert measured["markdown_content"][block["start"]:block["end"]] == block["locator"]["quote"]


def test_page_preview_renders_only_requested_page_without_ocr():
    result = extract(request(pdf(), "pdf", render_page="2", ocr_mode="off"))
    assert len(result["image_refs"]) == 1
    assert result["metadata"]["page"] == 2
    image = Image.open(io.BytesIO(base64.b64decode(result["image_refs"][0]["image_data"])))
    assert image.format == "JPEG"


def test_grpc_auth_fails_closed_when_api_key_not_configured(monkeypatch):
    monkeypatch.delenv("DOCREADER_API_KEY", raising=False)
    monkeypatch.delenv("DOCREADER_ALLOW_INSECURE", raising=False)
    import asyncio
    import grpc
    from grpc_server import create_server
    from proto import docreader_pb2 as pb, docreader_pb2_grpc as rpc

    async def verify():
        server, port = await create_server()
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                client = rpc.DocReaderStub(channel)
                with pytest.raises(grpc.aio.AioRpcError) as exc:
                    await client.ListEngines(pb.ListEnginesRequest())
                assert exc.value.code() == grpc.StatusCode.UNAUTHENTICATED
        finally:
            await server.stop(0)

    asyncio.run(verify())
    with pytest.raises(ValueError):
        extract(request(pdf(), "pdf", render_page="99"))
