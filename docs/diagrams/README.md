# DocuMind 项目图解

[打开本地学习导航](index.html) · [阅读带书签的 PDF](DocuMind-Atlas.pdf) · [下载 draw.io 源图](DocuMind-RAG.drawio)

建议先读 **01 → 03 → 07 → 09 → 10 → 12 → 16**。试着讲清一份运维手册何时能被搜到、一次提问如何找到证据、模型最终读到什么，以及断线和答错时如何排查。

| 想讲清的问题 | 高清流程图 |
| --- | --- |
| 哪些服务在运行，先检查哪里 | [01 系统整体架构](png/01-architecture.png) · [02 部署与启动顺序](png/02-deployment.png) |
| 文件如何变成可检索、可更新的知识 | [03 文档入库与索引](png/03-ingestion.png) · [04 多模态解析与结构分块](png/04-parsing.png) · [05 知识库与文档生命周期](png/05-lifecycle.png) · [06 异步任务与一致性](png/06-async.png) |
| 一道题如何找到并使用证据 | [07 检索、补查与回答](png/07-retrieval.png) · [08 混合检索与数据库索引](png/08-hybrid.png) · [09 Agent 规划与动态补查](png/09-agent.png) · [10 统一证据快照与上下文预算](png/10-evidence.png) · [11 多轮会话与临时附件](png/11-conversation.png) |
| 多实例如何保证任务、资源和配置可控 | [12 多实例问答与断线接管](png/12-cluster.png) · [13 模型调用与资源调度](png/13-batching.png) · [14 身份、审计与配置生效](png/14-operations.png) |
| 如何定位失败并验证改进 | [15 追踪、回放与索引修复](png/15-diagnostics.png) · [16 DM200 测评与失败归因](png/16-evaluation.png) |

在本地浏览器打开 `docs/diagrams/index.html`，用方向键翻页，双击放大，拖动查看细节。每页附自测题、参考答案和源码链接。在线浏览仓库时可以直接点表中的高清图。学习导航会加载 `png/` 下的图片，跳转源码需要保留仓库目录结构。

图解依据 `e43a8e2` 的实现和本机部署配置绘制。运维手册、版本对比与融合算例用于演示。第 16 页对比 Documind快速回答和 Documind智能推理的成绩，V8 的计时、重试与判分口径见 [DM200 测评结果](../../evaluation/README.md)。
