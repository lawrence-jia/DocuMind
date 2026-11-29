# 业务变更审计日志（Biz Change Log）技术架构与设计规范

本文档阐述 DocuMind 系统中业务变更审计日志（Biz Change Log）的设计动机、分层架构、核心技术机制及业务接入规范。

---

## 一、 系统概述与设计动机

DocuMind 管理知识库、文档切片、意图决策树及系统权限等核心资产。对上述资产的变更（增、删、改、启停状态切换等）属于高风险操作。系统需要记录每一次变更的完整上下文，以满足合规审计、故障溯源与操作复盘的需求。

### 1. 核心需求
1. **完整要素记录**：记录操作人身份（ID、用户名、角色）、访问源（客户端 IP、User-Agent）、目标实体（业务类型、业务主键）、操作类型、执行方法及时间戳。
2. **前后快照与差量对比（Diff）**：存储变更前后的数据快照，并自动计算字段级差异（JSON Pointer 格式），直观展示哪些属性被修改。
3. **安全脱敏与体积控制**：自动过滤密码、Token、API Key 等敏感凭据；对知识库正文与高维向量等大数据做截断或脱敏，防止日志库膨胀与隐私泄露。
4. **事务强一致性与失败追踪**：将日志落库与业务事务解耦。业务事务回滚时，仍须记录带有失败原因的操作日志，确保恶意操作或异常尝试可溯源。

---

## 二、 架构分层与组件关系

审计日志机制横跨四个模块，采用自底向上的单向依赖设计：

```
┌─────────────────────────────────────────────────────────────┐
│                       L4-console                            │
│  - BizChangeLogController (REST API: 分页/详情/CSV导出)      │
│  - AuditRetentionJob (定时清理过期日志)                        │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                  L2-kb / L3-rag / L1-identity               │
│  - 业务 Service/Controller 标注 @LogRecord 注解               │
│  - 业务方法内注入 BizChangeLogContext 记录前后快照             │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                       L1-repository                         │
│  - BizChangeLogRecordService (实现 ILogRecordService)       │
│  - BizChangeLogDO & BizChangeLogMapper (访问 t_biz_change_log)
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                       L0-foundation                         │
│  - BizChangeBizType (业务实体类型常量)                         │
│  - BizChangeOperationType (操作动作类型常量)                  │
│  - BizChangeLogContext (快照上下文、Diff 计算与脱敏引擎)        │
└─────────────────────────────────────────────────────────────┘
```

各层核心职责如下：

### 1. L0-foundation：规范与切面上下文
- **[BizChangeBizType.java](../../backend/documind-L0-foundation/src/main/java/com/documind/foundation/constants/BizChangeBizType.java)**：定义业务对象类型枚举常量，包含 `KNOWLEDGE_BASE`、`KNOWLEDGE_DOCUMENT`、`KNOWLEDGE_CHUNK`、`INTENT_TREE`、`QUERY_TERM_MAPPING`、`SAMPLE_QUESTION` 及 `USER`。
- **[BizChangeOperationType.java](../../backend/documind-L0-foundation/src/main/java/com/documind/foundation/constants/BizChangeOperationType.java)**：定义操作动作枚举常量，包含 `CREATE`、`UPDATE`、`DELETE`、`ENABLE`、`DISABLE`、`TOGGLE`、`PASSWORD` 及 `PROCESS`。
- **[BizChangeLogContext.java](../../backend/documind-L0-foundation/src/main/java/com/documind/foundation/constants/BizChangeLogContext.java)**：负责管理当前线程的快照上下文，提供脱敏过滤和基于 RFC 6901 JSON Pointer 的结构化差量比对算法。

### 2. L1-repository：实体定义与持久化引擎
- **[BizChangeLogDO.java](../../backend/documind-L1-repository/src/main/java/com/documind/repository/audit/dao/entity/BizChangeLogDO.java)**：对应 PostgreSQL 的 `t_biz_change_log` 数据表，快照与 Diff 字段采用 `JsonbTypeHandler` 映射为 PostgreSQL `JSONB` 类型。
- **[BizChangeLogRecordService.java](../../backend/documind-L1-repository/src/main/java/com/documind/repository/audit/service/impl/BizChangeLogRecordService.java)**：实现 `bizlog-sdk` 的 `ILogRecordService` 接口，负责组装审计实体并执行跨事务落库。

### 3. L4-console：管控端点与生命周期维护
- **[BizChangeLogController.java](../../backend/documind-L4-console/src/main/java/com/documind/console/audit/controller/BizChangeLogController.java)**：提供分页检索、单条详情查看及 CSV 导出接口，所有端点强制要求 `admin` 角色。
- **AuditRetentionJob**：提供日志保留策略查询与过期历史数据自动归档清理。

---

## 三、 核心技术机制

### 1. 声明式切面与 SpEL 动态求值
项目集成 `mzt-biz-log` 框架。开发者通过在业务方法上声明 `@LogRecord` 注解，利用 Spring 表达式语言（SpEL）在运行时解析动态上下文参数：

```java
@LogRecord(
    type = BizChangeBizType.KNOWLEDGE_BASE,
    subType = BizChangeOperationType.UPDATE,
    bizNo = "{{#kbId}}",
    success = "修改知识库",
    fail = "业务操作失败",
    extra = BizChangeLogContext.SNAPSHOT_EXPRESSION
)
```

- `bizNo`：提取业务唯一标识，支持从入参表达式（如 `{{#id}}`）或返回值表达式（如 `{{#_ret.id}}`）动态提取。
- `extra`：通过 `BizChangeLogContext.SNAPSHOT_EXPRESSION`（即 `{{#bizChangeSnapshot}}`）将当前线程暂存的 JSON 快照包提取并传递给持久化处理器。

### 2. 字段级 Diff 计算
`BizChangeLogContext` 将修改前与修改后的 Java 实体序列化为 Jackson `JsonNode` 树，并进行深度优先递归比对：

1. **对象节点比对**：遍历属性名称集合并递归比对子节点，路径拼接格式为 `/fieldName`。
2. **数组节点比对**：根据数组索引比对元素，路径拼接格式为 `/index`。
3. **差异收集输出**：当发现值变更时，生成包含路径、修改前值和修改后值的结构化节点，并存入 ArrayNode。

输出示例：
```json
[
  {
    "field": "/name",
    "before": "测试知识库A",
    "after": "生产知识库A"
  },
  {
    "field": "/embeddingModel",
    "before": "text-embedding-3-small",
    "after": "bge-m3"
  }
]
```

### 3. 递归脱敏与体积保护（Sanitization）
为避免将密码、密钥或过大正文存入审计库，`BizChangeLogContext.sanitize()` 实施双重防御策略：
- **敏感键正则脱敏**：键名匹配 `password`、`secret`、`token`、`apikey`、`api_key`、`authorization`、`fileurl`、`sourcelocation`、`content`、`embedding`、`vector` 时，其值统一置为 `"[REDACTED]"`。
- **字符串长度硬截断**：文本属性值长度超过 2048 字符时自动截断，并在末尾追加省略标记 `…`，防止大文本与向量特征撑爆数据库。

### 4. 事务生命周期感知与独立事务持久化
业务方法通常在 `@Transactional` 环境下执行。若审计日志直接随业务事务落库，一旦业务异常回滚，审计记录也将随之丢失。`BizChangeLogRecordService` 采用以下方案解决该问题：

1. **事务同步器注册**：调用 `TransactionSynchronizationManager.registerSynchronization`，注册回调监听事务完成事件。
2. **状态判定**：在 `afterCompletion(int status)` 回调中判定事务状态：
   - 若 `status == STATUS_COMMITTED`，保留修改后快照与 Diff，标记 `success = true`。
   - 若 `status != STATUS_COMMITTED`，清空修改后快照与 Diff，将描述重置为“业务事务未提交”，错误信息标记为“业务事务已回滚”，标记 `success = false`。
3. **独立事务隔离（REQUIRES_NEW）**：调用 `persist()` 方法时，使用 `TransactionTemplate` 将传播行为设为 `PROPAGATION_REQUIRES_NEW`。审计日志在独立事务中完成插入，即使外层事务发生任何异常均不会影响日志落库。

---

## 四、 业务接入规范与标准示例

接入审计日志遵循三步规范：

### 步骤 1：注入审计上下文
在 Service 实现类中注入 `BizChangeLogContext`：
```java
@Service
@RequiredArgsConstructor
public class KnowledgeBaseServiceImpl implements KnowledgeBaseService {

    @Autowired
    private BizChangeLogContext audit = new BizChangeLogContext(
            new ObjectMapper().findAndRegisterModules()
    );
    // ...
}
```

### 步骤 2：标注 `@LogRecord` 注解
在需要审计的方法上标注注解，常量取自 `BizChangeBizType` 与 `BizChangeOperationType`：
```java
@Override
@Transactional(rollbackFor = Exception.class)
@LogRecord(
    type = BizChangeBizType.KNOWLEDGE_BASE,
    subType = BizChangeOperationType.UPDATE,
    bizNo = "{{#kbId}}",
    success = "修改知识库",
    fail = "业务操作失败",
    extra = BizChangeLogContext.SNAPSHOT_EXPRESSION
)
public void rename(String kbId, KnowledgeBaseUpdateDTO requestParam) {
    // 业务逻辑
}
```

### 步骤 3：保存前后快照
在更新数据前留存对象副本，在更新数据后调用 `audit.put()`：
```java
// 1. 获取变更前数据并复制
KnowledgeBaseDO kb = lockKnowledgeBase(kbId);
var auditBefore = BeanUtil.copyProperties(kb, KnowledgeBaseDO.class);

// 2. 执行业务变更
kb.setName(normalizeName(requestParam.getName()));
kb.setUpdatedBy(UserContext.getUsername());
knowledgeBaseMapper.updateById(kb);

// 3. 提交至审计上下文
audit.put(kbId, auditBefore, kb);
```

注：对于只产生新增或删除的场景：
- 新增操作：`audit.put(id, null, newObject)`。
- 删除操作：`audit.put(id, beforeObject, null)`。
- 若方法因业务规则判定无需记录日志（如重复提交），可调用 `audit.skip()` 跳过落库。

---

## 五、 数据表结构说明

审计数据统一持久化至 PostgreSQL 表 `t_biz_change_log`：

| 列名 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `id` | `VARCHAR(64)` | PRIMARY KEY | 雪花算法生成的主键 ID |
| `biz_type` | `VARCHAR(64)` | NOT NULL | 业务实体类型（来自 BizChangeBizType） |
| `biz_id` | `VARCHAR(64)` | NOT NULL | 业务实体唯一主键 |
| `operation_type` | `VARCHAR(32)` | NOT NULL | 操作动作类型（来自 BizChangeOperationType） |
| `action_desc` | `VARCHAR(512)` | | 业务动作描述文案 |
| `before_snapshot` | `JSONB` | | 变更前数据快照（脱敏后 JSON） |
| `after_snapshot` | `JSONB` | | 变更后数据快照（脱敏后 JSON） |
| `change_diff` | `JSONB` | | 字段级变更差量数组 |
| `operator_id` | `VARCHAR(64)` | | 操作人用户唯一 ID |
| `operator_name` | `VARCHAR(128)` | | 操作人用户名 |
| `operator_role` | `VARCHAR(64)` | | 操作人角色（admin / user） |
| `success` | `BOOLEAN` | NOT NULL | 业务操作最终是否成功提交 |
| `error_message` | `TEXT` | | 失败时的异常或回滚描述 |
| `class_name` | `VARCHAR(255)` | | 触发操作的 Java 全限定类名 |
| `method_name` | `VARCHAR(255)` | | 触发操作的 Java 方法名 |
| `ip` | `VARCHAR(64)` | | 客户端真实 IP（支持解析 X-Forwarded-For） |
| `user_agent` | `VARCHAR(512)` | | 客户端浏览器与系统标识 |
| `create_time` | `TIMESTAMP` | NOT NULL | 记录创建时间 |

---

## 六、 管理控制与数据保留策略

1. **接口访问控制**：所有审计查询接口（`GET /biz-change-logs`、`GET /biz-change-logs/{id}`、`GET /biz-change-logs/export`）均集成 Sa-Token 鉴权，调用 `StpUtil.checkRole("admin")` 确保仅超级管理员有权访问。
2. **CSV 导出**：导出接口在响应头设置 `Cache-Control: no-store` 与动态文件名，支持基于过滤条件全量导出审计日志文件。
3. **保留策略**：系统后台配置 `AuditRetentionJob` 定时任务，按照预设的数据生命周期策略归档或物理删除过期记录，确保系统存储空间的长期健康。
