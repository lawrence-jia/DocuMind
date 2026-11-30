# WeKnora DocReader extraction components

Source: https://github.com/Tencent/WeKnora
Commit: `cbdcebabf48c5ee2d6868b370326aa8341703f62`
Imported: 2026-11-12

The Python modules in docreader/ are copied unchanged from the local upstream checkout. Package initializers are intentionally empty to load only the selected parsers. Tencent copyright and MIT terms are retained in WEKNORA-LICENSE.

DocuMind owns the gRPC adapter, OCR completion, engine routing, persistence and UI outside vendor/. The upstream document model contains legacy chunk fields; DocuMind ignores those fields and imports only content, images, metadata and source_blocks.

The wire schema in ../proto/docreader.proto is also adapted from the same upstream commit; added fields and ReadUpload preserve upstream field numbers. Java source structure alignment and HTML table handling are adaptations of internal/sourceloc and docparser logic under the same MIT license.
