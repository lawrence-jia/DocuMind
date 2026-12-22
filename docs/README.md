# DocuMind 文档

第一次运行项目，先看[本机部署](../deploy/README.md)和[前端入口](../frontend/README.md)。想了解项目如何演进，可以从[开发复盘](DocuMind开发复盘.md)开始。

[16 张项目图解](diagrams/README.md)从上传文档讲到检索、回答和失败归因。可在本地打开[学习导航](diagrams/index.html)，逐页自测并跟读源码，也可以阅读[带书签的 PDF](diagrams/DocuMind-Atlas.pdf)。

| 想了解什么 | 从这里读 |
| --- | --- |
| 请求经过哪些模块，在哪里鉴权和写审计 | [架构总览](02-architecture/01-overview.md) · [后端设计](02-architecture/02-backend-design.md) |
| 文档怎样解析、分块、发布，任务失败如何恢复 | [文档入库](02-architecture/03-document-pipeline.md) · [异步任务](02-architecture/05-async-tasks.md) |
| 检索何时补查，模型最终看到了什么 | [问答链路与证据快照](02-architecture/04-rag-pipeline.md) · [RAG 检索笔记](RAG检索笔记.md) |
| 如何接入 Keel，按问题切换快速问答和智能推理 | [智能推理接入与回调](02-architecture/06-keel-agent.md) |
| 如何判断证据是否充分，何时允许通用回答 | [JEV 判断条件](02-architecture/07-jev-agent.md) · [V8 回答策略](02-architecture/11-evidence-policy.md) |
| 如何用原文定位漏召回、预览和撤回修复 | [反馈索引](反馈索引.md) |
| 断线接管、取消和节点退出是否符合预期 | [双实例与批处理验证](优化.md) |
| 如何解读 200 题结果、复核失败案例 | [DM200 评测](../evaluation/README.md) · [开发复盘](DocuMind开发复盘.md) |

## 历史资料

[历史评测](历史评测/README.md)保留原始实验的条件、限制和故障记录。查看本机报告、逐题明细和论文，请在本地打开 `历史评测/本机资料.md`。这些文件由 Git 忽略。

数据库结构随 [Flyway 迁移](../backend/documind-L4-app/src/main/resources/db/migration/)更新。运行参数与服务端口见[部署说明](../deploy/README.md)。
