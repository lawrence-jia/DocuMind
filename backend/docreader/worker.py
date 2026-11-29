"""A request owns a process group, so timeouts reclaim native parsers and OCR."""
import json
import logging
import sys
from pathlib import Path

from pipeline import extract

if __name__ == "__main__":
    logging.basicConfig(stream=sys.stderr, level=logging.WARNING)
    try:
        payload = json.load(sys.stdin)
        source = payload.pop("_file_path", None)
        result = extract(payload, Path(source).read_bytes() if source else None)
    except Exception as error:
        logging.exception("Document extraction failed")
        result = {"error": str(error), "markdown_content": ""}
    json.dump(result, sys.stdout, ensure_ascii=False)
