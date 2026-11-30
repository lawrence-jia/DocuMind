#!/usr/bin/env python3
"""Check DocuMind's production SQL boundaries."""

from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parent.parent
JDBC_IMPORT = re.compile(r"import org\.springframework\.jdbc\.core\.[\w.]*"
                         r"(?:JdbcTemplate|JdbcOperations|JdbcClient);")
WILDCARD = re.compile(r"(?:\bSELECT\s+(?:(?:DISTINCT|ALL)\s+)?(?:\w+\.)?|,\s*\w+\.)\*", re.IGNORECASE)
DYNAMIC_LAST = re.compile(r'\.last\((?!\s*"[^"\r\n]*"\s*\))')
VECTOR_ADAPTERS = {"PgVectorStoreAdmin.java", "PgVectorStoreService.java"}


def main():
    issues = []
    for source in (ROOT / "backend").glob("*/src/main/**/*"):
        if source.suffix != ".java" and not source.name.endswith("Mapper.xml"):
            continue
        content = source.read_text(encoding="utf-8")
        path = source.relative_to(ROOT)
        if JDBC_IMPORT.search(content) and (
            source.name not in VECTOR_ADAPTERS or "repository/vector/pg" not in path.as_posix()
        ):
            issues.append(f"{path}: move Spring JDBC access to a persistence adapter")
        if WILDCARD.search(content):
            issues.append(f"{path}: explicitly list the SELECT projection")
        if source.suffix == ".xml" and "${" in content:
            issues.append(f"{path}: bind Mapper parameters with #{{...}}")
        if source.suffix == ".java" and DYNAMIC_LAST.search(content):
            issues.append(f"{path}: use parameter binding or a fixed SQL literal in .last()")
    if issues:
        sys.exit("\n".join(sorted(issues)))


if __name__ == "__main__":
    main()
