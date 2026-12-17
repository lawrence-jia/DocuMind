"""Probe the authenticated parser API using the DocReader virtualenv."""
import os
import sys
from pathlib import Path

import grpc

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'backend/docreader'))
from proto import docreader_pb2 as pb, docreader_pb2_grpc as rpc

with grpc.insecure_channel('127.0.0.1:' + os.environ['DOCREADER_GRPC_PORT']) as channel:
    engines = rpc.DocReaderStub(channel).ListEngines(
        pb.ListEnginesRequest(), metadata=(('x-api-key', os.environ['DOCREADER_API_KEY']),), timeout=3
    ).engines
    if not any(e.name == 'builtin' and e.available and {'pdf', 'doc', 'docx'} <= set(e.file_types) for e in engines):
        sys.exit('DocReader requires PDF, DOC and DOCX support. Check LibreOffice.')
