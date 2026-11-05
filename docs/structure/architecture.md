# DocuMind 后端模块架构

沿用项目现有编号：L1～L5 是五层业务架构，L0 是所有层共享的公共地基。新增 RAG 放在 L3，不改动已有层级或整体重命名模块。

本页按 2026-11-04 当前源码更新，区分代码已存在与业务闭环已完成。

## 各层任务

| 层 | 当前模块 | 任务与边界 |
|---|---|---|
| L0 公共地基 | documind-L0-foundation | Result、异常、用户上下文、HTTP、事务消息、MyBatis 通用配置；不感知知识库或对话业务 |
| L1 能力层 | documind-L1-repository | 对象存储、pgvector、Embedding、ChatClient 契约；处理技术协议，不决定会话权限和 RAG 流程 |
| L1 能力层 | documind-L1-doc | MIME 检测、解析与分块；不负责对话编排 |
| L1 能力层 | documind-L1-identity | 登录、用户和角色、请求身份上下文 |
| L2 业务域 | documind-L2-kb | 知识库/文档/分块管理、启停与归属规则、任务与资源生命周期；向 L3 提供只读目录和统一检索接口 |
| L3 对话域 | documind-L3-rag | RAG 入口、检索编排、Prompt/引用、SSE 契约，以及会话/消息/任务持久化；真实模型生成和流传输待接入 |
| L4 管理域 | documind-L4-console | 管理配置和统计聚合；当前主要实现设置读取，不能把看板页面算作已有后端统计业务 |
| L5 启动装配 | documind-L5-app | 启动类、模块依赖与环境配置；不在启动模块实现 RAG 业务 |

依赖只向下，不允许向上或平级循环。L0 作为公共地基可被各层直接依赖；L5 可以装配多个下层模块，不要求请求逐层经过 L4。

## 当前主要依赖

```mermaid
flowchart TD
    App[L5 app 启动装配] --> Console[L4 console 管理配置]
    App --> Rag[L3 rag 对话编排]
    App --> KB[L2 kb 知识库]
    App --> Identity[L1 identity 身份]
    Console --> KB
    Console --> Repository[L1 repository 存取与模型协议]
    Rag --> KB
    Rag --> Repository
    KB --> Repository
    KB --> Doc[L1 doc 解析分块]
    Repository --> Foundation[L0 foundation 公共地基]
    Doc --> Foundation
    Identity --> Foundation
```

图省略各层到 L0 的重复箭头，完整直接依赖以各模块 POM 为准。

## RAG 模块内部职责

| 包/接口 | 本轮职责 |
|---|---|
| rag.controller | HTTP 参数、登录身份和返回结构；只读共享库选项已实现，POST chat 预留明确返回 501 |
| rag.controller.dto / vo | 请求与对外响应；不把知识库 DO、模型地址或 Collection 暴露给普通用户 |
| rag.config | TopK、余弦距离阈值、证据字符预算和输出 Token 上限 |
| rag.retrieval | 用所选知识库的模型计算问题向量，调用 L2 检索并筛选相关性 |
| rag.prompt | 证据裁剪、引用编号和模型消息组装 |
| rag.stream | meta/message/sources/finish/error/cancel 的名称及载荷契约，本轮不发送虚假 SSE |
| kb.service.KnowledgeBaseCatalog | L2 只读业务边界，过滤未初始化和已删除的共享库 |
| kb.service.KnowledgeVectorSearchService | 复用已有启停、删除、空间/文档归属过滤，不在 L3 重写 SQL |
| repository.chat.ChatClient | L1 流式模型契约；ConfiguredChatClient 按配置路由，OpenAI 兼容适配器负责 HTTP、流解析、超时与取消，不负责 SSE 和持久化 |

本轮 ChatClient 与既有 Embedding 一样暂驻 repository，避免为了骨架拆迁所有模型代码。未来独立 L1-ai-engine 时可整体迁移模型能力，不能让两个 L1 模块互相依赖。

## 本轮实际完成范围

- 新增 L3-rag Maven 模块，在父模块和 L5-app 中装配，能从启动模块编译整个依赖链。
- 新增普通登录用户共享库选项接口，保留知识库管理 HTTP 接口的管理员边界。
- 已有可单独调用/测试的基础检索和 Prompt 组装服务。
- 固定 ChatClient、请求和 SSE 载荷契约；会话/消息/任务持久化已实现，L1 已有配置驱动 OpenAI 兼容流式适配，L3 生成编排尚未接入。
- POST /rag/v3/chat 仍返回 HTTP 501，不登记无人执行的任务；旧前端仍需后续同步改造。

L3 的 DO、Mapper、会话与任务服务均位于 rag 模块，由 L5 增加扫描 `com.documind.rag.dao.mapper`。旧数据库需执行 `20261103_rag_conversations.sql`；迁移文件不会自动执行。

## 后续预留

L1-ai-engine、audit、mcp、L2-ingest 尚未作为独立模块实现。L3 对话能力统一使用当前的 documind-L3-rag 名称，历史文档中的 L3-chat 是早期规划名。

会话/任务持久化和 L1 模型协议适配已具备，下一步由 L3 串联生成与 SSE，并验证实际供应商；不要把 L4 管理接口当作聊天的必经层。
