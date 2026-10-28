# 上传资源控制、管理权限、原文件预览与诊断（KB-22～24）

## 上传资源控制

`KnowledgeUploadFilter` 在 Spring MVC multipart 解析之前运行，覆盖本地文件和 URL 导入的上传入口。路径按解码、去除矩阵参数后的应用内路径匹配，包含 context-path 的部署也能正确限流。

所有实例使用 Redis 的 `documind:kb:upload:permits` 共享带租期信号量。默认最多 4 个在途请求，满载返回 HTTP 429 和 Retry-After；Redis 不可用或配置不一致返回 503，避免无限放行。正常和异常结束都释放许可，持有期间每三分之一租期续期；失联进程不再续期，许可到期可回收。

`rag.kb.upload.max-concurrent` 默认 4，`lease-seconds` 默认 120。各实例应一致。已有 Redis 许可总数与配置不同时会拒绝上传；调整总数应先停止上传并协调所有实例，清理空闲旧信号量后再启用新配置。租约依赖 Redis 连通，失联不能强制终止不响应中断的在途存储 I/O。

Nginx 配置请求上限 100m，并为 413 提供 JSON 消息；后端仍为单文件 50MB、总请求 100MB。前端已有单文件大小检查。修改的 Nginx 配置经过临时容器 `nginx -t`，未替换正在运行的前端容器。

## URL 文件导入

`RemoteFileFetcher` 注入独立的 `PublicFileHttpClient`，不再使用可访问任意地址的通用客户端。模型和其他受信任内部服务继续使用原客户端。

仅接受 HTTP/HTTPS，不允许 URL 内携带用户名和密码。发起连接前检查主机解析结果，实际连接使用的 DNS 再次过滤；排除本机、私网、链路本地、共享地址和保留地址。IPv6 限定全球单播范围并排除本地及文档地址。域名解析含禁止地址即拒绝，不只挑其中一个公网地址。

关闭代理、自动重定向和 Cookie/认证处理；每个重定向目标重新校验，最多跟随 5 次，不把自定义认证头带往新目标。重定向响应、HTTP 错误响应以及元数据处理异常会关闭连接。错误仅保留状态等摘要，不读取/记录服务端错误正文。远程字节限制仍同时检查 Content-Length 和实际流读取量。

这意味着 URL 导入默认不能访问 localhost、内网 Java 接口或内网文件服务。它与前端调用本地 Java 后端的反向代理是两条不同的链路，后者不受该客户端影响。后续确需导入内网文件时应另行定义可信来源规则，不直接关闭公网检查。

## 管理权限

当前采用共享知识库，所有 `/knowledge-base` 及其子路径统一为管理员管理接口，包括列表、详情、上传、编辑、删除、搜索、分块、原文件、正文预览、分块日志和调度记录。

`KnowledgeAccessConfiguration` 的拦截器在现有登录校验及 UserContext 填充后执行，使用数据库加载的 admin 角色；普通用户即使知道其他资源 ID 也返回 403。OPTIONS 保持预检行为。当前没有私有库/租户隔离，createdBy 仅作审计。

普通用户通过问答入口使用共享知识库。内部 Service 检索、MQ 和定时任务不走该管理 HTTP 拦截器。此规则不把其他 `/chat` 等业务路径自动改为管理员权限。

## 原文件预览

PDF/历史图片先使用 Axios 的鉴权请求取得源文件字节，再生成正确 MIME 的 Blob URL，交给 iframe/img。关闭、切换和卸载均取消在途请求、回收 URL；迟到请求不创建新 URL，也不覆盖当前预览。Excel 继续使用已有带鉴权的二进制路径。

Markdown、TXT、CSV 从原文件解码，保留原始格式字符；支持 UTF-8 和带 BOM 的 UTF-16，错误编码明确提示转换或下载查看。Markdown 正常渲染，TXT 使用纯文本容器，CSV 由原文生成表格。Office 等其他格式通过 `/preview` 查看提取正文，不承诺保留原排版。

文件接口继续使用编码后的 Content-Disposition 文件名；测试验证中文/空格名称及源字节不会改变。未新增长期 Token 查询参数或公开文件接口。

KB-27 补齐主动内容隔离：仅 PDF、普通栅格图片允许 inline，其余格式（含 HTML、SVG、未知格式）默认 attachment。所有源文件响应添加 X-Content-Type-Options:nosniff、沙箱 CSP（不允许脚本或应用同源权限）和 private,no-store。下载字节不修改；PDF/栅格图片继续鉴权 Blob 预览，历史 SVG 关闭应用内预览，不再创建同源主动内容 Blob。新增响应头回归与原有权限回归共 10 项、前端解码及安全预览白名单 11 项检查通过，未进行真实浏览器脚本执行演练。

## 阶段诊断与保留

分块日志新增 stage：validate、extract、chunk、embed、persist。每阶段开始前以短事务记录阶段及上一阶段耗时，然后才执行解析/模型 I/O；不在记录日志的数据库事务中等待外部模型。失联恢复时仍有最后一个检查点。

正常异常路径在 finally 计算当前阶段耗时，发布事务回滚后，用独立失败事务写入诊断摘要。不能用迟到任务覆盖已成功或已失败的终态。块数表示本次成功发布数量，所以失败时为 0；旧索引仍保留不代表本次发布成功。

前端展示执行阶段；错误摘要移除 URL 和常见凭据字段并限制长度。不主动记录原文正文、向量值或远程错误响应。默认保留 90 天，可通过 `rag.kb.logs.retention-days` 调整；每天只删除到期终态日志，运行任务和知识库资源归属记录保留。

新增管理员 API：`GET /knowledge-base/docs/{docId}/schedule-executions?current=1&size=20`，单页最多 100，只返回执行 ID、状态、摘要和起止时间。分块日志查询也限制单页 100。本轮未新增独立调度日志页面。

## 迁移与验证

在此前任务与资源生命周期迁移之后执行 `20261028_kb_diagnostic_stage.sql`；全新库使用完整 schema。迁移只在隔离测试 schema 验证重复执行，未应用到业务库。

本轮 24 项后端定向测试通过，包含 6 项真实 PostgreSQL 测试和 2 项真实 Redis 测试；使用随机 schema/Redis key 并回收，不改动业务表及生产上传信号量。另有 5 项前端源文件解码检查、3 个前端修改文件语法检查，以及 Nginx 配置检查通过。未运行全量测试或完整前端构建，未做真实浏览器预览和公网目标下载演练。

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
DOCUMIND_TEST_REDIS_URL=redis://127.0.0.1:6379 \
DOCUMIND_TEST_REDIS_PASSWORD='<test-password>' \
mvn -B -ntp -f backend/pom.xml -pl documind-L2-kb -am \
  '-Dtest=PublicFileHttpClientTest,KnowledgeWebBoundaryTest,KnowledgeUploadRedisTest,KnowledgeFileResponseTest,KnowledgeResourceLifecycleTest#parseFailure*+modelFailure*+databaseFailure*+logRetention*+diagnosticMigration*+crashedWorker*,KnowledgeDocumentChunkingTest#refresh*' \
  -Dsurefire.failIfNoSpecifiedTests=false test
node frontend/scripts/test-document-preview.mjs
```
