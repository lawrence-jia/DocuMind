# WeKnora DocReader extraction components

Source: https://github.com/Tencent/WeKnora
Commit: `cbdcebabf48c5ee2d6868b370326aa8341703f62`
Imported: 2026-11-12

The Python parsers in docreader/ are from the local upstream checkout. The table parser references the original issue here (https://github.com/Tencent/WeKnora/issues/2768). Package initializers are intentionally empty to load only the selected parsers. Tencent copyright and MIT terms are retained in THIRD-PARTY-LICENSE.txt.

DocuMind owns the gRPC adapter, OCR completion, engine routing, persistence and UI outside vendor/. The upstream document model contains legacy chunk fields; DocuMind ignores those fields and imports only content, images, metadata and source_blocks.

The wire schema in ../proto/docreader.proto is also adapted from the same upstream commit; added fields and ReadUpload preserve upstream field numbers. Java source structure alignment and HTML table handling are adaptations of internal/sourceloc and docparser logic under the same MIT license.

## Document processing and retrieval

DocuMind's adaptive document chunking and retrieval context implementation is adapted in Java
from Tencent WeKnora, under its MIT license. See THIRD-PARTY-LICENSE.txt in this directory.
Reference checkout: cbdcebabf48c5ee2d6868b370326aa8341703f62.

Source correspondence:
- internal/infrastructure/chunker/{strategy,profiler,heading_splitter,heuristic_splitter,splitter,tokens,budget}.go
- internal/application/service/knowledge_index_content.go
- internal/application/service/chat_pipeline/{merge,merge_expand}.go
- internal/application/service/graph.go (entity relationship source-chunk cross-products)

DocuMind adaptations: Java Unicode codepoint offsets, PostgreSQL business-scope filtering,
private resource:// references, current-body merge verification, durable optional postprocessing,
and web configuration / preview. This does not embed or execute WeKnora's Go services.

Additional adaptations include source alignment, image recognition, local query expansion, rank fusion, maximal marginal relevance, context assembly and progressive retrieval. The chunk splitting fixtures were produced from the referenced implementation.

The tokenizer, BM25F scoring, bridge term extraction and DPP selection build on techniques from SAG2.
