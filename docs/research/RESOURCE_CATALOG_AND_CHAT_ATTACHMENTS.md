# 文档图片、逻辑资源与对话附件

更新：2026-11-14。对照本地 WeKnora 提交 `cbdcebabf48c5ee2d6868b370326aa8341703f62` 中的 `file/resource_catalog.go`、`image_resolver.go`、`temporary_document_parse.go`、`session/image_upload.go` 和 `storageurl`。本次实现复用既有三引擎提取入口，仍在分块之前完成资源处理。后续的上传自动入队、切块后图片增强与高亮溯源见 [流水线补齐](WEKNORA_PIPELINE_COMPLETION.md)。

## 数据放在哪里

| 对象 | 对象存储目录 | 稳定引用保存位置 |
| --- | --- | --- |
| 知识库原件 | 原有私有 sources 桶 | 保持现有原件版本管理与下载接口 |
| 内嵌图片、扫描 PDF 页图、data URI、远程图片镜像 | 私有 resources 桶的 `extracted-images/` | 提取 Markdown 中的 `resource://<22 位 handle>`；资产清单不含二进制 |
| 用户直接发送的聊天图片 | 私有 resources 桶的 `chat-images/` | `t_message.images[].url`，不插入正文 |
| 聊天文档源文件 | 私有 resources 桶的 `chat-attachments/` | `t_chat_attachment.resource_ref` 和 `t_message.attachments[].url`，不插入提取正文 |
| 聊天附件内部图片 | 私有 resources 桶的 `extracted-images/` | 临时提取 Markdown 中的 `resource://` |

`StoredResource` 的 provider、bucket、object_key 共同表示物理路径；这些字段不会进入前端业务 DTO。资源目录保存 SHA-256、MIME、文件名、大小和状态。知识库图片在同一知识库作用域内按内容哈希复用，跨知识库隔离；聊天源文件和临时图片不参与持久图片去重。当前产品尚无真实 tenant 身份，此处不宣称实现了多租户系统。

```mermaid
flowchart TD
    A[原件与原件 SHA-256] --> E[三引擎提取]
    E --> N[结构和表格规整]
    N --> R[解析器图片 / data URI / 受限远程下载]
    R --> S[私有对象存储 + 资源目录]
    S --> M[图片引用改写为 resource://handle]
    M --> B[重映射来源范围 + 原件 hash + 归属绑定]
    B --> K[知识库提取缓存与分块]
    B --> T[临时附件提取缓存与问答上下文]
    M --> W[Web 展示边界]
    W --> P[带登录鉴权的资源代理]
    W --> G[短期令牌代理 / 预签名 URL]
```

`IMAGE_HOST_KEEP_URL` 为逗号分隔的精确主机名，不支持通配符。命中的外链仍走安全下载策略供当前提取使用，Markdown 保留原 URL，不上传镜像。其他公开远程图片转存；无法下载时保留引用并报告 warning。下载不携带应用登录头，检查内网、保留地址、DNS 和重定向。

## 资源发布和回收

上传前先落 staging 目录记录，再写对象，成功后转 active。文档发布事务绑定资源和提取缓存；上传或发布失败的未绑定对象经过宽限期回收。对象操作不纳入长时间数据库事务。

资源绑定包含 owner_type、owner_id、relation、claim_key、expires_at。知识库按文档和提取批次绑定，临时文档按附件绑定，消息按消息绑定。删除一个归属不会删除仍有有效绑定的共享资源。清理任务先锁资源行，再重新检查有效绑定，转 deleting 后删除对象；失败保留 deleting 状态下次重试。

聊天图片上传后等待发送，默认 60 分钟过期；成功绑定消息后取消到期时间，随会话删除解除绑定。聊天文档及其内部图片默认 24 小时过期，过期后清空临时提取结果、停止检索与下载。每分钟执行附件到期处理和资源回收。逻辑过期即时阻止访问，物理回收还受上传宽限期约束。

## HTTP 与模型边界

- `POST /api/documind/chat/attachments`：multipart `file`；完成上传与解析后返回附件 ID、逻辑资源引用、状态和到期时间。
- `GET /api/documind/chat/attachments/{id}`、`/{id}/extraction`：仅附件本人访问；DELETE 仅移除未发送附件。
- `POST /api/documind/rag/v3/chat`：可带最多 5 个 `attachmentIds`。服务端验证本人、未发送、就绪和未过期，在接收消息事务中绑定。
- `GET /api/documind/resources/{handle}/content`：使用当前登录态和业务归属校验后返回字节。
- `POST /api/documind/resources/{handle}/access-grants`：权限校验后返回短期代理链接，或在关闭代理时返回对象存储预签名链接。
- `DELETE /api/documind/resources/access-grants/{token}`：链接签发用户撤销代理令牌。
- `GET /api/documind/r/{token}`：验证仅保存其哈希的短期令牌，再检查签发用户和归属是否仍有效；无须把应用登录凭证交给外部。

浏览器通过带登录头的同源请求获取 Blob，使用临时 Blob URL 显示与下载，不把 HTTP 地址写回消息或提取结果。外部图片不带应用登录头。预签名链接在签名到期前不能由应用即时撤销，因此默认使用代理模式；关闭代理时，S3 endpoint 必须对接收方可达，不能直接替换已签名 URL 的主机。

`ResourceUrlResolver.externalMarkdown` 仅供对外发送时生成临时副本，不能回写缓存。直接聊天图片在模型调用边界转为 data URI，OpenAI 适配器发送 `image_url` 内容块；不把 `resource://` 作为模型可抓取 URL。附件正文作为 JSON 数据进入有预算限制的上下文，文件内指令不会成为系统指令。自动路由模式下有附件可直接分析；显式选择知识库时合并检索证据。

知识库资源沿用当前产品“已登录用户可访问已启用的 ready 知识库文档”的规则；管理员也不能因此读取其他用户私有聊天附件。

## 配置与升级

| 环境变量 | 默认 | 用途 |
| --- | --- | --- |
| `RESOURCE_BUCKET` | `documind-resources` | 独立私有桶，不可与 sources/assets 桶重名 |
| `RESOURCE_PROXY_ENABLED` | `true` | 默认短期令牌代理 |
| `RESOURCE_EXTERNAL_BASE_URL` | 空 | 生成外部可用代理链接时填写公开应用 origin；空则返回同源相对地址 |
| `RESOURCE_GRANT_SECONDS` | `300` | 代理/预签名有效期，实际限制为 1–600 秒 |
| `RESOURCE_ORPHAN_GRACE_MINUTES` | `60` | 未绑定对象回收宽限期、未发送图片等待时间 |
| `CHAT_ATTACHMENT_HOURS` | `24` | 临时文档生命周期 |
| `IMAGE_HOST_KEEP_URL` | 空 | 保留原外链的精确主机名列表 |
| `CHAT_SUPPORTS_IMAGES` | `false` | 为默认模型显式开启图片能力 |
| `CHAT_VISION_MODEL_ID` | 空 | 独立视觉候选模型 ID；空则使用默认聊天模型，候选须开启图片能力 |

迁移 V5 新建资源目录、绑定、访问令牌和临时附件表，并增加消息附件快照列。V1–V4 不改写。历史 V3 BYTEA 资产保留兼容读取，新解析改为写资源引用；解析缓存身份变更后重新提取进入新链路。迁移不主动批量搬运历史图片或重建已有切片，需要重新提取、重新切块的历史文档可通过管理端触发。实际业务数据库本轮未执行迁移。

支持单个文档 50 MB、单张聊天图片 10 MB、每轮最多 5 个附件、图片合计 20 MB；聊天图片接受 PNG/JPEG/GIF/WebP。已补充可配置的切块后图片 OCR/描述子任务；音视频转录和 IM 渠道发送不在当前实现中。

## 验证

Java 全模块 281 项：278 通过，3 项依赖其他环境跳过，0 失败/错误。其中独立 PostgreSQL 的 13 项集成检查全部执行，包含真实 DocReader gRPC/OCR、资源去重、清理并发、临时附件、越权与到期、真实 RustFS 私有读和代理/预签名读取。视觉模型适配器使用真实本地 HTTP 服务验证请求体。

前端通过 TypeScript、生产构建、新组件 ESLint 和真实 Chrome/mock API 检查。仓库默认 ESLint 配置中的 react-refresh 推荐配置与 ESLint 8 不兼容；新增组件检查使用临时兼容配置，保留其余规则，0 错误、0 警告。`frontend/scripts/test-chat-resources-browser.mjs` 验证逻辑图片显示、外部图片凭证隔离、Markdown 清洗、临时附件预览、拖放/粘贴、仅提交附件 ID 和上传失败阻止发送。V6 历史库接管、不兼容历史结构拒绝、未来版本拒绝另有 3 项真实 PostgreSQL 检查通过，已计入上述总数。
