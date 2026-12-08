"""DocReader gRPC boundary. Each conversion owns a killable process group."""
import asyncio
import base64
import hmac
import json
import os
from pathlib import Path
import signal
import sys
import tempfile

import grpc
from grpc_health.v1 import health, health_pb2, health_pb2_grpc
from proto import docreader_pb2 as pb, docreader_pb2_grpc as rpc
from pipeline import MAX_FILE_BYTES, engine_catalog


class Reader(rpc.DocReaderServicer):
    def __init__(self):
        self.slots = asyncio.Semaphore(int(os.getenv("DOCREADER_MAX_WORKERS", "2")))
        self.children = set()

    async def authorize(self, context):
        expected = os.getenv("DOCREADER_API_KEY", "")
        if not expected:
            if os.getenv("DOCREADER_ALLOW_INSECURE", "").lower() in ("1", "true"):
                return
            await context.abort(grpc.StatusCode.UNAUTHENTICATED, "DocReader API key is not configured")
        supplied = dict(context.invocation_metadata()).get("x-api-key", "")
        if not hmac.compare_digest(supplied, expected):
            await context.abort(grpc.StatusCode.UNAUTHENTICATED, "Invalid DocReader key")

    async def ListEngines(self, request, context):
        await self.authorize(context)
        engines = []
        for engine in engine_catalog()["engines"]:
            if engine["name"] == "builtin":
                engines.append(pb.ParserEngineInfo(name="builtin", description="通用文档解析",
                    file_types=engine["file_types"], available=engine["available"],
                    ocr=engine["ocr"], ocr_languages=engine["ocr_languages"]))
        return pb.ListEnginesResponse(engines=engines)

    async def GetInfo(self, request, context):
        await self.authorize(context)
        return pb.GetInfoResponse(version="documind-2", commit_id="weknora-cbdcebab")

    async def ReadUpload(self, frames, context):
        await self.authorize(context)
        try:
            await asyncio.wait_for(self.slots.acquire(), 1)
        except TimeoutError:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Document parser is busy")
        try:
            with tempfile.TemporaryDirectory(prefix="docreader-upload-") as directory:
                source = Path(directory) / "source"
                header, size = None, 0
                with source.open("wb") as output:
                    async for frame in frames:
                        kind = frame.WhichOneof("payload")
                        if kind == "header" and header is None and size == 0:
                            header = frame.header
                            if header.url or header.file_content:
                                await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Use uploaded bytes, not URLs or header payloads")
                        elif kind == "data" and header is not None:
                            if len(frame.data) > 256 * 1024:
                                await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Upload frame too large")
                            size += len(frame.data)
                            if size > MAX_FILE_BYTES:
                                await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "File exceeds size limit")
                            output.write(frame.data)
                        else:
                            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Expected one header followed by file frames")
                if header is None or not size:
                    await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Empty file upload")
                result = await self.convert(header, source, context)
                for frame in self.frames(result):
                    yield frame
        finally:
            self.slots.release()

    async def ReadStream(self, request, context):
        async def upload():
            header = pb.ReadRequest()
            header.CopyFrom(request)
            header.ClearField("file_content")
            yield pb.UploadFrame(header=header)
            for start in range(0, len(request.file_content), 64 * 1024):
                yield pb.UploadFrame(data=request.file_content[start:start + 64 * 1024])
        async for frame in self.ReadUpload(upload(), context):
            yield frame

    async def convert(self, header, source, context):
        if header.config.parser_engine not in {"", "builtin"}:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "Only builtin is executed by DocReader")
        payload = {"file_name": header.file_name, "file_type": header.file_type,
                   "config": {"parser_engine": "builtin", "parser_engine_overrides": dict(header.config.parser_engine_overrides)},
                   "_file_path": str(source)}
        child = await asyncio.create_subprocess_exec(sys.executable, str(Path(__file__).with_name("worker.py")),
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
            start_new_session=True)
        self.children.add(child)
        try:
            output, _ = await asyncio.wait_for(child.communicate(json.dumps(payload).encode()),
                int(os.getenv("DOCREADER_TIMEOUT_SECONDS", "300")))
            if child.returncode:
                await context.abort(grpc.StatusCode.INTERNAL, "Document parser process failed")
            return json.loads(output)
        except TimeoutError:
            await context.abort(grpc.StatusCode.DEADLINE_EXCEEDED, "Document extraction timed out")
        finally:
            if child.returncode is None:
                try:
                    os.killpg(child.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            await child.wait()
            self.children.discard(child)

    @staticmethod
    def frames(result):
        blocks = [pb.SourceBlock(start=b["start"], end=b["end"], locator_json=json.dumps(b["locator"], ensure_ascii=False))
                  for b in result.get("source_blocks", [])]
        yield pb.ReadStreamResponse(meta=pb.ReadStreamMeta(markdown_content=result.get("markdown_content", ""),
            error=result.get("error", ""), image_count=len(result.get("image_refs", [])), source_blocks=blocks,
            metadata={str(k): json.dumps(v, ensure_ascii=False) for k, v in result.get("metadata", {}).items()}))
        for image in result.get("image_refs", []):
            yield pb.ReadStreamResponse(image=pb.ImageRef(original_ref=image["original_ref"], mime_type=image["mime_type"],
                image_data=base64.b64decode(image["image_data"]), ocr_text=image.get("ocr_text", ""), source_type=image.get("source_type", "")))


async def create_server(address="127.0.0.1:0", reader=None):
    server = grpc.aio.server(maximum_concurrent_rpcs=int(os.getenv("DOCREADER_MAX_WORKERS", "2")) * 2,
        options=[("grpc.max_receive_message_length", MAX_FILE_BYTES + 65536), ("grpc.max_send_message_length", 64 * 1024 * 1024)])
    rpc.add_DocReaderServicer_to_server(reader or Reader(), server)
    checks = health.aio.HealthServicer()
    health_pb2_grpc.add_HealthServicer_to_server(checks, server)
    await checks.set("", health_pb2.HealthCheckResponse.SERVING)
    port = server.add_insecure_port(address)
    await server.start()
    return server, port


async def main():
    reader = Reader()
    server, _ = await create_server("0.0.0.0:" + os.getenv("DOCREADER_GRPC_PORT", "50051"), reader)
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, lambda: asyncio.create_task(server.stop(5)))
    try:
        await server.wait_for_termination()
    finally:
        await server.stop(0)
        for child in tuple(reader.children):
            if child.returncode is None:
                try:
                    os.killpg(child.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            await child.wait()


if __name__ == "__main__":
    asyncio.run(main())
