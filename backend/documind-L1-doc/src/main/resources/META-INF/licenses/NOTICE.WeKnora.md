DocuMind's adaptive document chunking and retrieval context implementation is adapted in Java
from Tencent WeKnora, under its MIT license. See WEKNORA-LICENSE in this directory.
Reference checkout: cbdcebabf48c5ee2d6868b370326aa8341703f62.

Source correspondence:
- internal/infrastructure/chunker/{strategy,profiler,heading_splitter,heuristic_splitter,splitter,tokens,budget}.go
- internal/application/service/knowledge_index_content.go
- internal/application/service/chat_pipeline/{merge,merge_expand}.go
- internal/application/service/graph.go (entity relationship source-chunk cross-products)

DocuMind adaptations: Java Unicode codepoint offsets, PostgreSQL business-scope filtering,
private resource:// references, current-body merge verification, durable optional postprocessing,
and web configuration / preview. This does not embed or execute WeKnora's Go services.
