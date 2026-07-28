# 后端接口文档

## 基础说明

### 统一响应格式

所有接口返回统一的 JSON 格式：

```json
{
  "code": "0",
  "message": "success",
  "data": { ... }
}
```

- `code`: 业务状态码，`0` 表示成功，非 `0` 表示失败
- `message`: 提示信息
- `data`: 响应数据

### 请求头

```
Content-Type: application/json
Authorization: <token>  // 登录后获取，除登录/注册等公开接口外都需要
```

### 分页格式

```typescript
interface PageResult<T> {
  records: T[];
  total: number;    // 总记录数
  size: number;     // 每页大小
  current: number;  // 当前页码
  pages: number;    // 总页数
}
```

---

## 认证模块

### 1. 用户登录

- **接口**: `POST /auth/login`
- **描述**: 用户登录获取 token
- **请求参数**:
  ```json
  {
    "username": "string",
    "password": "string"
  }
  ```
- **响应数据**: `User` 对象（含 token）

### 2. 获取当前用户信息

- **接口**: `GET /user/me`
- **描述**: 获取当前登录用户信息
- **响应数据**: `CurrentUser` 对象

### 3. 用户登出

- **接口**: `POST /auth/logout`
- **描述**: 用户登出
- **响应数据**: `void`

---

## 会话管理模块

### 1. 获取会话列表

- **接口**: `GET /conversations`
- **描述**: 获取当前用户的会话列表
- **响应数据**: `ConversationVO[]`
  ```typescript
  interface ConversationVO {
    conversationId: string;
    title: string;
    lastTime?: string;
  }
  ```

### 2. 获取会话消息

- **接口**: `GET /conversations/{conversationId}/messages`
- **描述**: 获取指定会话的消息列表
- **路径参数**: `conversationId: string`
- **响应数据**: `ConversationMessageVO[]`
  ```typescript
  interface ConversationMessageVO {
    id: number | string;
    conversationId: string;
    role: string;           // "user" | "assistant"
    content: string;
    thinkingContent?: string | null;
    thinkingDuration?: number | null;
    vote: number | null;    // 1: like, -1: dislike, null: 未评价
    createTime?: string;
  }
  ```

### 3. 重命名会话

- **接口**: `PUT /conversations/{conversationId}`
- **描述**: 修改会话标题
- **路径参数**: `conversationId: string`
- **请求参数**:
  ```json
  {
    "title": "string"
  }
  ```
- **响应数据**: `void`

### 4. 删除会话

- **接口**: `DELETE /conversations/{conversationId}`
- **描述**: 删除指定会话
- **路径参数**: `conversationId: string`
- **响应数据**: `void`

---

## 知识库管理模块

### 1. 获取分块策略

- **接口**: `GET /knowledge-base/chunk-strategies`
- **描述**: 获取可用的文档分块策略
- **响应数据**: `ChunkStrategyOption[]`
  ```typescript
  interface ChunkStrategyOption {
    value: string;
    label: string;
    defaultConfig: Record<string, number>;
  }
  ```

### 2. 获取知识库列表

- **接口**: `GET /knowledge-base`
- **描述**: 分页获取知识库列表
- **查询参数**:
  - `current`: number (页码，默认 1)
  - `size`: number (每页大小，默认 10)
  - `name`: string (可选，名称模糊搜索)
- **响应数据**: `PageResult<KnowledgeBase>`
  ```typescript
  interface KnowledgeBase {
    id: string;
    name: string;
    embeddingModel: string;
    collectionName: string;
    createdBy?: string | null;
    documentCount?: number;
    createTime?: string;
    updateTime?: string;
  }
  ```

### 3. 获取知识库详情

- **接口**: `GET /knowledge-base/{id}`
- **路径参数**: `id: string`
- **响应数据**: `KnowledgeBase`

### 4. 创建知识库

- **接口**: `POST /knowledge-base`
- **请求参数**:
  ```json
  {
    "name": "string",
    "embeddingModel": "string"
  }
  ```
- **响应数据**: `string` (返回知识库 ID)

### 5. 更新知识库

- **接口**: `PUT /knowledge-base/{id}`
- **路径参数**: `id: string`
- **请求参数**:
  ```json
  {
    "name": "string",
    "embeddingModel": "string"
  }
  ```
- **响应数据**: `void`

### 6. 删除知识库

- **接口**: `DELETE /knowledge-base/{id}`
- **路径参数**: `id: string`
- **响应数据**: `void`

---

## 文档管理模块

### 1. 获取文档列表

- **接口**: `GET /knowledge-base/{kbId}/docs`
- **描述**: 分页获取指定知识库下的文档
- **路径参数**: `kbId: string`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `status`: string (可选)
  - `keyword`: string (可选，搜索)
- **响应数据**: `PageResult<KnowledgeDocument>`
  ```typescript
  interface KnowledgeDocument {
    id: string;
    kbId: string;
    docName: string;
    sourceType?: string | null;
    sourceLocation?: string | null;
    scheduleEnabled?: number | null;
    scheduleCron?: string | null;
    enabled?: boolean | null;
    chunkCount?: number | null;
    fileUrl?: string | null;
    fileType?: string | null;
    fileSize?: number | null;
    processMode?: string | null;
    chunkStrategy?: string | null;
    chunkConfig?: string | null;
    pipelineId?: string | number | null;
    status?: string | null;
    createdBy?: string | null;
    updatedBy?: string | null;
    createTime?: string | null;
    updateTime?: string | null;
    chunksEdited?: boolean | null;
  }
  ```

### 2. 搜索文档

- **接口**: `GET /knowledge-base/docs/search`
- **描述**: 全局搜索文档
- **查询参数**:
  - `keyword`: string
  - `limit`: number (默认 8)
- **响应数据**: `KnowledgeDocumentSearchItem[]`
  ```typescript
  interface KnowledgeDocumentSearchItem {
    id: string;
    kbId: string | number;
    docName: string;
    kbName?: string | null;
  }
  ```

### 3. 上传文档

- **接口**: `POST /knowledge-base/{kbId}/docs/upload`
- **描述**: 上传文档到知识库
- **路径参数**: `kbId: string`
- **请求类型**: `multipart/form-data`
- **表单字段**:
  - `sourceType`: "file" | "url"
  - `file`: File (sourceType=file 时必填)
  - `sourceLocation`: string (sourceType=url 时必填)
  - `scheduleEnabled`: boolean
  - `scheduleCron`: string
  - `processMode`: "chunk" | "pipeline"
  - `chunkStrategy`: string
  - `chunkConfig`: string
  - `pipelineId`: string
- **响应数据**: `KnowledgeDocument`

### 4. 获取文档详情

- **接口**: `GET /knowledge-base/docs/{docId}`
- **路径参数**: `docId: string`
- **响应数据**: `KnowledgeDocument`

### 5. 更新文档

- **接口**: `PUT /knowledge-base/docs/{docId}`
- **路径参数**: `docId: string`
- **请求参数**:
  ```json
  {
    "docName": "string",
    "processMode": "string",
    "chunkStrategy": "string",
    "chunkConfig": "string",
    "pipelineId": "string",
    "sourceLocation": "string",
    "scheduleEnabled": 0,
    "scheduleCron": "string"
  }
  ```
- **响应数据**: `void`

### 6. 删除文档

- **接口**: `DELETE /knowledge-base/docs/{docId}`
- **路径参数**: `docId: string`
- **响应数据**: `void`

### 7. 启用/禁用文档

- **接口**: `PATCH /knowledge-base/docs/{docId}/enable`
- **路径参数**: `docId: string`
- **查询参数**: `value: boolean`
- **响应数据**: `void`

### 8. 触发文档分块

- **接口**: `POST /knowledge-base/docs/{docId}/chunk`
- **路径参数**: `docId: string`
- **响应数据**: `void`

### 9. 预览文档内容

- **接口**: `GET /knowledge-base/docs/{docId}/preview`
- **路径参数**: `docId: string`
- **响应数据**: `string` (HTML 或纯文本)

### 10. 下载文档文件

- **接口**: `GET /knowledge-base/docs/{docId}/file`
- **路径参数**: `docId: string`
- **响应类型**: `application/octet-stream`
- **响应数据**: `ArrayBuffer` (二进制文件流)

---

## 文档块管理模块

### 1. 获取文档块列表

- **接口**: `GET /knowledge-base/docs/{docId}/chunks`
- **描述**: 分页获取文档块
- **路径参数**: `docId: string`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `enabled`: number (可选，1/0)
- **响应数据**: `PageResult<KnowledgeChunk>`
  ```typescript
  interface KnowledgeChunk {
    id: string;
    kbId?: string;
    docId: string;
    chunkIndex?: number | null;
    content?: string | null;
    contentHash?: string | null;
    charCount?: number | null;
    tokenCount?: number | null;
    enabled?: number | null;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 2. 创建文档块

- **接口**: `POST /knowledge-base/docs/{docId}/chunks`
- **路径参数**: `docId: string`
- **请求参数**:
  ```json
  {
    "content": "string",
    "index": 0,
    "chunkId": "string"
  }
  ```
- **响应数据**: `KnowledgeChunk`

### 3. 更新文档块

- **接口**: `PUT /knowledge-base/docs/{docId}/chunks/{chunkId}`
- **路径参数**: `docId: string`, `chunkId: string`
- **请求参数**:
  ```json
  {
    "content": "string"
  }
  ```
- **响应数据**: `void`

### 4. 删除文档块

- **接口**: `DELETE /knowledge-base/docs/{docId}/chunks/{chunkId}`
- **路径参数**: `docId: string`, `chunkId: string`
- **响应数据**: `void`

### 5. 启用/禁用文档块

- **接口**: `PATCH /knowledge-base/docs/{docId}/chunks/{chunkId}/enable`
- **路径参数**: `docId: string`, `chunkId: string`
- **查询参数**: `value: boolean`
- **响应数据**: `void`

### 6. 批量启用/禁用文档块

- **接口**: `PATCH /knowledge-base/docs/{docId}/chunks/batch-enable`
- **路径参数**: `docId: string`
- **查询参数**: `value: boolean`
- **请求参数**:
  ```json
  {
    "chunkIds": ["string"]
  }
  ```
- **响应数据**: `void`

---

## 用户管理模块

### 1. 获取用户列表

- **接口**: `GET /users`
- **描述**: 分页获取用户列表
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `keyword`: string (可选，搜索用户名)
- **响应数据**: `PageResult<UserItem>`
  ```typescript
  interface UserItem {
    id: string;
    username: string;
    role: string;
    avatar?: string | null;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 2. 创建用户

- **接口**: `POST /users`
- **请求参数**:
  ```json
  {
    "username": "string",
    "password": "string",
    "role": "string",
    "avatar": "string"
  }
  ```
- **响应数据**: `string` (返回用户 ID)

### 3. 更新用户

- **接口**: `PUT /users/{id}`
- **路径参数**: `id: string`
- **请求参数**:
  ```json
  {
    "username": "string",
    "password": "string",
    "role": "string",
    "avatar": "string"
  }
  ```
- **响应数据**: `void`

### 4. 删除用户

- **接口**: `DELETE /users/{id}`
- **路径参数**: `id: string`
- **响应数据**: `void`

### 5. 修改密码

- **接口**: `PUT /user/password`
- **请求参数**:
  ```json
  {
    "currentPassword": "string",
    "newPassword": "string"
  }
  ```
- **响应数据**: `void`

---

## 系统设置模块

### 1. 获取系统设置

- **接口**: `GET /rag/settings`
- **描述**: 获取系统配置信息
- **响应数据**: `SystemSettings`
  ```typescript
  interface SystemSettings {
    upload: {
      maxFileSize: number;
      maxRequestSize: number;
    };
    rag: {
      default: {
        collectionName: string;
        dimension: number;
        metricType: string;
      };
      queryRewrite: { enabled: boolean };
      rateLimit: {
        global: {
          enabled: boolean;
          maxConcurrent: number;
          maxWaitSeconds: number;
          leaseSeconds: number;
          pollIntervalMs: number;
        };
      };
      memory: {
        historyKeepTurns: number;
        summaryStartTurns: number;
        summaryEnabled: boolean;
        summaryMaxChars: number;
        titleMaxLength: number;
      };
    };
    ai: {
      providers: Record<string, {
        url: string;
        apiKey?: string | null;
        endpoints: Record<string, string>;
      }>;
      selection: {
        failureThreshold: number;
        openDurationMs: number;
      };
      stream: { messageChunkSize: number };
      chat: ModelGroup;
      embedding: ModelGroup;
      rerank: ModelGroup;
    };
  }
  ```

---

## 意图树管理模块

### 1. 获取意图树

- **接口**: `GET /intent-tree/trees`
- **描述**: 获取意图树结构
- **响应数据**: `IntentNodeTree[]`
  ```typescript
  interface IntentNodeTree {
    id: number;
    intentCode: string;
    name: string;
    level: number;
    parentCode?: string | null;
    description?: string | null;
    examples?: string | null;
    collectionName?: string | null;
    mcpToolId?: string | null;
    topK?: number | null;
    kind?: number | null;
    sortOrder?: number | null;
    enabled?: number | null;
    promptSnippet?: string | null;
    promptTemplate?: string | null;
    paramPromptTemplate?: string | null;
    children?: IntentNodeTree[];
  }
  ```

### 2. 创建意图节点

- **接口**: `POST /intent-tree`
- **请求参数**: `IntentNodeCreatePayload`
  ```typescript
  interface IntentNodeCreatePayload {
    kbId?: string;
    intentCode: string;
    name: string;
    level: number;
    parentCode?: string | null;
    description?: string | null;
    examples?: string[];
    mcpToolId?: string | null;
    topK?: number | null;
    kind?: number | null;
    sortOrder?: number | null;
    enabled?: number | null;
    promptSnippet?: string | null;
    promptTemplate?: string | null;
    paramPromptTemplate?: string | null;
  }
  ```
- **响应数据**: `string` (返回节点 ID)

### 3. 更新意图节点

- **接口**: `PUT /intent-tree/{id}`
- **路径参数**: `id: number | string`
- **请求参数**: `IntentNodeUpdatePayload`
  ```typescript
  interface IntentNodeUpdatePayload {
    name?: string;
    level?: number;
    parentCode?: string | null;
    description?: string | null;
    examples?: string[];
    collectionName?: string | null;
    mcpToolId?: string | null;
    topK?: number | null;
    kind?: number | null;
    sortOrder?: number | null;
    enabled?: number | null;
    promptSnippet?: string | null;
    promptTemplate?: string | null;
    paramPromptTemplate?: string | null;
  }
  ```
- **响应数据**: `void`

### 4. 删除意图节点

- **接口**: `DELETE /intent-tree/{id}`
- **路径参数**: `id: number | string`
- **响应数据**: `void`

### 5. 批量启用意图节点

- **接口**: `POST /intent-tree/batch/enable`
- **请求参数**:
  ```json
  {
    "ids": [1, 2, 3]
  }
  ```
- **响应数据**: `void`

### 6. 批量禁用意图节点

- **接口**: `POST /intent-tree/batch/disable`
- **请求参数**:
  ```json
  {
    "ids": [1, 2, 3]
  }
  ```
- **响应数据**: `void`

### 7. 批量删除意图节点

- **接口**: `POST /intent-tree/batch/delete`
- **请求参数**:
  ```json
  {
    "ids": [1, 2, 3]
  }
  ```
- **响应数据**: `void`

---

## 示例问题管理模块

### 1. 获取 RAG 示例问题

- **接口**: `GET /rag/sample-questions`
- **描述**: 获取用于 RAG 的示例问题列表
- **响应数据**: `SampleQuestion[]`
  ```typescript
  interface SampleQuestion {
    id: string;
    title?: string | null;
    description?: string | null;
    question: string;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 2. 获取示例问题列表（分页）

- **接口**: `GET /sample-questions`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `keyword`: string (可选)
- **响应数据**: `PageResult<SampleQuestion>`

### 3. 创建示例问题

- **接口**: `POST /sample-questions`
- **请求参数**:
  ```json
  {
    "title": "string",
    "description": "string",
    "question": "string"
  }
  ```
- **响应数据**: `string` (返回 ID)

### 4. 更新示例问题

- **接口**: `PUT /sample-questions/{id}`
- **路径参数**: `id: string`
- **请求参数**: `SampleQuestionPayload`
  ```typescript
  interface SampleQuestionPayload {
    title?: string | null;
    description?: string | null;
    question?: string | null;
  }
  ```
- **响应数据**: `void`

### 5. 删除示例问题

- **接口**: `DELETE /sample-questions/{id}`
- **路径参数**: `id: string`
- **响应数据**: `void`

---

## 业务变更日志模块

### 1. 获取变更日志列表

- **接口**: `GET /biz-change-logs`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `bizType`: string
  - `bizId`: string
  - `operationType`: string
  - `operatorId`: string
  - `operatorName`: string
  - `success`: boolean
  - `beginTime`: string
  - `endTime`: string
- **响应数据**: `PageResult<BizChangeLog>`
  ```typescript
  interface BizChangeLog {
    id: string;
    bizType: string;
    bizId: string;
    operationType: string;
    actionDesc?: string | null;
    beforeSnapshot?: string | null;
    afterSnapshot?: string | null;
    changeDiff?: string | null;
    operatorId?: string | null;
    operatorName?: string | null;
    operatorRole?: string | null;
    success: boolean;
    errorMessage?: string | null;
    className?: string | null;
    methodName?: string | null;
    ip?: string | null;
    userAgent?: string | null;
    createTime?: string | null;
  }
  ```

### 2. 获取变更日志详情

- **接口**: `GET /biz-change-logs/{id}`
- **路径参数**: `id: string`
- **响应数据**: `BizChangeLog`

---

## 术语映射模块

### 1. 获取术语映射列表

- **接口**: `GET /mappings`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `keyword`: string (可选)
- **响应数据**: `PageResult<QueryTermMapping>`
  ```typescript
  interface QueryTermMapping {
    id: string;
    sourceTerm: string;
    targetTerm: string;
    matchType: number;
    priority: number;
    enabled: boolean;
    remark?: string | null;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 2. 创建术语映射

- **接口**: `POST /mappings`
- **请求参数**:
  ```json
  {
    "sourceTerm": "string",
    "targetTerm": "string",
    "matchType": 0,
    "priority": 0,
    "enabled": true,
    "remark": "string"
  }
  ```
- **响应数据**: `string` (返回 ID)

### 3. 更新术语映射

- **接口**: `PUT /mappings/{id}`
- **路径参数**: `id: string`
- **请求参数**: `QueryTermMappingPayload`
- **响应数据**: `void`

### 4. 删除术语映射

- **接口**: `DELETE /mappings/{id}`
- **路径参数**: `id: string`
- **响应数据**: `void`

---

## RAG 追踪模块

### 1. 获取追踪运行列表

- **接口**: `GET /rag/traces/runs`
- **查询参数**:
  - `current`: number (默认 1)
  - `size`: number (默认 10)
  - `traceId`: string
  - `conversationId`: string
  - `taskId`: string
  - `status`: string
- **响应数据**: `PageResult<RagTraceRun>`
  ```typescript
  interface RagTraceRun {
    traceId: string;
    traceName?: string | null;
    entryMethod?: string | null;
    conversationId?: string | null;
    taskId?: string | null;
    userName?: string | null;
    username?: string | null;
    userId?: string | null;
    status?: string | null;
    errorMessage?: string | null;
    durationMs?: number | null;
    ttftMs?: number | null;
    question?: string | null;
    startTime?: string | null;
    endTime?: string | null;
  }
  ```

### 2. 获取追踪详情

- **接口**: `GET /rag/traces/runs/{traceId}`
- **路径参数**: `traceId: string`
- **响应数据**: `RagTraceDetail`
  ```typescript
  interface RagTraceDetail {
    run: RagTraceRun;
    nodes: RagTraceNode[];
  }
  ```

### 3. 获取追踪节点列表

- **接口**: `GET /rag/traces/runs/{traceId}/nodes`
- **路径参数**: `traceId: string`
- **响应数据**: `RagTraceNode[]`
  ```typescript
  interface RagTraceNode {
    traceId: string;
    nodeId: string;
    parentNodeId?: string | null;
    depth?: number | null;
    nodeType?: string | null;
    nodeName?: string | null;
    className?: string | null;
    methodName?: string | null;
    status?: string | null;
    errorMessage?: string | null;
    durationMs?: number | null;
    startTime?: string | null;
    endTime?: string | null;
    extraData?: string | null;
  }
  ```

---

## 知识图谱模块

### 1. 获取知识图谱

- **接口**: `GET /admin/kg/graph`
- **描述**: 获取知识图谱子图或全图
- **查询参数**:
  - `entity`: string (可选，实体名称，空则取全图)
  - `collection`: string (可选，知识库 collectionName)
  - `doc`: string (可选，文档 ID)
  - `depth`: number (可选，遍历深度)
  - `limit`: number (可选，限制节点数)
- **响应数据**: `GraphView`
  ```typescript
  interface GraphView {
    nodes: GraphNode[];
    edges: GraphEdge[];
    truncated: boolean;
  }
  ```

### 2. 检索实体标签

- **接口**: `GET /admin/kg/labels`
- **查询参数**:
  - `keyword`: string (可选，为空取热门标签)
  - `limit`: number (默认 50)
- **响应数据**: `string[]`

---

## 仪表盘模块

### 1. 获取概览数据

- **接口**: `GET /admin/dashboard/overview`
- **查询参数**: `window`: "24h" | "7d" | "30d" (默认 "24h")
- **响应数据**: `DashboardOverview`
  ```typescript
  interface DashboardOverview {
    window: string;
    compareWindow: string;
    updatedAt: number;
    kpis: {
      totalUsers: DashboardKpi;
      activeUsers: DashboardKpi;
      totalSessions: DashboardKpi;
      sessions24h: DashboardKpi;
      totalMessages: DashboardKpi;
      messages24h: DashboardKpi;
    };
  }
  ```

### 2. 获取性能指标

- **接口**: `GET /admin/dashboard/performance`
- **查询参数**: `window`: "24h" | "7d" | "30d" (默认 "24h")
- **响应数据**: `DashboardPerformance`
  ```typescript
  interface DashboardPerformance {
    window: string;
    avgLatencyMs: number;
    p95LatencyMs: number;
    successRate: number;
    errorRate: number;
    noDocRate: number;
    slowRate: number;
  }
  ```

### 3. 获取趋势数据

- **接口**: `GET /admin/dashboard/trends`
- **查询参数**:
  - `metric`: string (指标名称)
  - `window`: "7d" | "30d" (默认 "7d")
  - `granularity`: "day" | "hour" (默认 "day")
- **响应数据**: `DashboardTrends`
  ```typescript
  interface DashboardTrends {
    metric: string;
    window: string;
    granularity: string;
    series: DashboardTrendSeries[];
  }
  ```

---

## 数据摄取模块

### 1. 获取管道列表

- **接口**: `GET /ingestion/pipelines`
- **查询参数**:
  - `pageNo`: number (默认 1)
  - `pageSize`: number (默认 10)
  - `keyword`: string (可选)
- **响应数据**: `PageResult<IngestionPipeline>`
  ```typescript
  interface IngestionPipeline {
    id: string;
    name: string;
    description?: string | null;
    createdBy?: string | null;
    nodes?: IngestionPipelineNode[];
    createTime?: string;
    updateTime?: string;
  }
  ```

### 2. 获取管道详情

- **接口**: `GET /ingestion/pipelines/{id}`
- **路径参数**: `id: string`
- **响应数据**: `IngestionPipeline`

### 3. 创建管道

- **接口**: `POST /ingestion/pipelines`
- **请求参数**: `IngestionPipelinePayload`
  ```typescript
  interface IngestionPipelinePayload {
    name: string;
    description?: string | null;
    nodes?: Array<{
      nodeId: string;
      nodeType: string;
      settings?: Record<string, unknown> | null;
      condition?: Record<string, unknown> | null;
      nextNodeId?: string | null;
    }>;
  }
  ```
- **响应数据**: `IngestionPipeline`

### 4. 更新管道

- **接口**: `PUT /ingestion/pipelines/{id}`
- **路径参数**: `id: string`
- **请求参数**: `IngestionPipelinePayload`
- **响应数据**: `IngestionPipeline`

### 5. 删除管道

- **接口**: `DELETE /ingestion/pipelines/{id}`
- **路径参数**: `id: string`
- **响应数据**: `void`

### 6. 获取任务列表

- **接口**: `GET /ingestion/tasks`
- **查询参数**:
  - `pageNo`: number (默认 1)
  - `pageSize`: number (默认 10)
  - `status`: string (可选)
- **响应数据**: `PageResult<IngestionTask>`
  ```typescript
  interface IngestionTask {
    id: string;
    pipelineId: string;
    sourceType?: string | null;
    sourceLocation?: string | null;
    sourceFileName?: string | null;
    status?: string | null;
    chunkCount?: number | null;
    errorMessage?: string | null;
    logs?: Array<{
      nodeId: string;
      nodeType: string;
      message?: string | null;
      durationMs?: number | null;
      success?: boolean | null;
      error?: string | null;
    }>;
    metadata?: Record<string, unknown> | null;
    startedAt?: string | null;
    completedAt?: string | null;
    createdBy?: string | null;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 7. 获取任务详情

- **接口**: `GET /ingestion/tasks/{id}`
- **路径参数**: `id: string`
- **响应数据**: `IngestionTask`

### 8. 获取任务节点

- **接口**: `GET /ingestion/tasks/{id}/nodes`
- **路径参数**: `id: string`
- **响应数据**: `IngestionTaskNode[]`
  ```typescript
  interface IngestionTaskNode {
    id: string;
    taskId: string;
    pipelineId: string;
    nodeId: string;
    nodeType: string;
    nodeOrder?: number | null;
    status?: string | null;
    durationMs?: number | null;
    message?: string | null;
    errorMessage?: string | null;
    output?: Record<string, unknown> | null;
    createTime?: string | null;
    updateTime?: string | null;
  }
  ```

### 9. 创建摄取任务

- **接口**: `POST /ingestion/tasks`
- **请求参数**: `IngestionTaskCreatePayload`
  ```typescript
  interface IngestionTaskCreatePayload {
    pipelineId: string;
    source: {
      type: string;
      location: string;
      fileName?: string | null;
      credentials?: Record<string, string>;
    };
    metadata?: Record<string, unknown>;
    vectorSpaceId?: Record<string, unknown>;
  }
  ```
- **响应数据**: `IngestionResult`
  ```typescript
  interface IngestionResult {
    taskId: string;
    pipelineId: string;
    status?: string | null;
    chunkCount?: number | null;
    message?: string | null;
  }
  ```

### 10. 上传文件创建任务

- **接口**: `POST /ingestion/tasks/upload`
- **请求类型**: `multipart/form-data`
- **查询参数**: `pipelineId: string`
- **表单字段**: `file: File`
- **响应数据**: `IngestionResult`

---

## 聊天与反馈模块

### 1. 停止任务

- **接口**: `POST /rag/v3/stop?taskId={taskId}`
- **查询参数**: `taskId: string`
- **响应数据**: `void`

### 2. 提交反馈

- **接口**: `POST /conversations/messages/{messageId}/feedback`
- **路径参数**: `messageId: string`
- **请求参数**:
  ```json
  {
    "vote": 1
  }
  ```
  - `vote`: 1 (like), -1 (dislike)
- **响应数据**: `void`

### 3. 取消反馈

- **接口**: `DELETE /conversations/messages/{messageId}/feedback`
- **路径参数**: `messageId: string`
- **响应数据**: `void`

---

## 其他说明

1. **认证**: 除登录接口外，所有接口都需要在请求头中携带 `Authorization: Bearer <token>`
2. **超时**: 前端设置请求超时时间为 60 秒
3. **错误处理**: 401 未登录时会自动跳转到登录页
4. **日期格式**: 统一使用 ISO 8601 字符串格式，如 `"2024-01-01T00:00:00Z"`
5. **布尔值**: 部分接口使用 `number` 类型表示布尔值（0/1）
