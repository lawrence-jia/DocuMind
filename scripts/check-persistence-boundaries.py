#!/usr/bin/env python3
"""Check DocuMind's production SQL and persistence boundaries (100% jOOQ)."""

from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parent.parent
FORBIDDEN_LEGACY = re.compile(
    r"(?:"
    r"import\s+com\.baomidou\.|"
    r"import\s+org\.apache\.ibatis\.|"
    r"import\s+org\.mybatis\.|"
    r"import\s+org\.springframework\.jdbc\.core\.[\w.]*(?:JdbcTemplate|JdbcOperations|JdbcClient);"
    r")"
)
DSL_IMPORT = re.compile(r"import\s+org\.jooq\.DSLContext;")
WILDCARD = re.compile(r"(?:\bSELECT\s+(?:(?:DISTINCT|ALL)\s+)?(?:\w+\.)?|,\s*\w+\.)\*", re.IGNORECASE)


def main():
    issues = []
    for source in (ROOT / "backend").glob("*/src/main/**/*"):
        if source.name.endswith("Mapper.xml"):
            issues.append(f"{source.relative_to(ROOT)}: legacy MyBatis Mapper XML must not exist")
            continue
        if source.suffix != ".java":
            continue
        content = source.read_text(encoding="utf-8")
        path = source.relative_to(ROOT)
        path_posix = path.as_posix()
        if FORBIDDEN_LEGACY.search(content):
            issues.append(f"{path}: legacy MyBatis-Plus / JdbcTemplate access is forbidden; use jOOQ")
        if "/controller/" in path_posix and DSL_IMPORT.search(content):
            issues.append(f"{path}: controllers must not inject DSLContext directly")
        if WILDCARD.search(content):
            issues.append(f"{path}: explicitly list the SELECT projection")
    if issues:
        sys.exit("\n".join(sorted(issues)))


if __name__ == "__main__":
    main()
