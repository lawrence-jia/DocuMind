# 身份认证与访问控制（Identity & Access Management）技术架构规范

本文档阐述 DocuMind 系统中身份认证模块（`L1-identity`）的设计目标、分层结构、关键技术机制以及数据交互契约。

---

## 一、 系统概述与设计目标

DocuMind 采用前后端分离架构。用户认证与访问控制模块为系统各业务子系统（知识库管理、文档解析切片、RAG 对话检索及控制台管理）提供统一的身份凭据核验、上下文传递与权限校验保障。

### 1. 核心设计原则
1. **状态实时一致性**：鉴权系统避免在客户端无状态令牌中固化角色权限，确保权限降级或账号封禁在下一次请求时即时生效。
2. **事务解耦的会话吊销**：会话状态变更挂钩底层数据库事务提交事件（`TransactionSynchronization`），防止因事务回滚导致会话被误清除。
3. **凭据安全防御**：遵循密码存储标准，规避加密算法长度缺陷，防御时序分析攻击，并在校验通过时完成历史明文凭据的就地升级。
4. **异步流式与跨域协议适配**：针对 Server-Sent Events（SSE）长连接与跨域资源共享（CORS）预检请求定制放行策略，保障打字机问答与跨域交互顺畅。
5. **跨线程上下文传递**：采用 `TransmittableThreadLocal` 方案，使认证上下文能够无损透传至线程池与异步编排流程。

---

## 二、 架构分层与组件关系

身份认证模块位于系统分层的 L1 层，依赖底层的通用基础设施 `L0-foundation`，并为上层业务模块 `L2-kb`、`L3-rag` 和 `L4-console` 提供身份与权限支撑。

```
┌─────────────────────────────────────────────────────────────┐
│              Web 前端 (React 18 + Zustand)                   │
│   - authStore (会话存储与拦截)  - RequireAdmin (路由守卫)    │
└──────────────────────────────┬──────────────────────────────┘
                               │ HTTP / SSE (携带 Token)
┌──────────────────────────────▼──────────────────────────────┐
│                    接入层拦截流水线 (L1)                     │
│   - SaInterceptor (Token 合法性核验、异步与预检放行)         │
│   - UserContextInterceptor (数据库实体加载、注入上下文)      │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                       业务接口层 (L1)                       │
│   - AuthController (/auth/login, /auth/logout)              │
│   - UserController (/user/me, /user/preferences, /users)    │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                       服务与安全层 (L1)                     │
│   - AuthService / AuthServiceImpl (登录逻辑、凭据置换)      │
│   - UserService / UserServiceImpl (生命周期、资料管理)      │
│   - PasswordService (BCrypt 哈希、长度防御、明文迁移)       │
│   - SaTokenStpInterfaceImpl (实时查库提供角色列表)           │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────▼──────────────────────────────┐
│                  上下文与基础实体 (L0 & 存储)                │
│   - UserContext / LoginUser (TransmittableThreadLocal)      │
│   - UserDO / UserMapper (MyBatis-Plus 对接 PostgreSQL)      │
│   - Sa-Token 核心组件 (会话与令牌管理)                       │
└─────────────────────────────────────────────────────────────┘
```

### 核心类清单及职责
- **[AuthController.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/controller/AuthController.java)**：提供 `/auth/login` 与 `/auth/logout` 两个基础认证端点。
- **[UserController.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/controller/UserController.java)**：提供普通用户的个人资料与偏好修改接口，以及面向管理员的用户全生命周期管理接口。
- **[AuthServiceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/impl/AuthServiceImpl.java)**：执行凭据校验、并发行锁控制及密码格式升级，完成 `StpUtil.login` 鉴权。
- **[UserServiceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/impl/UserServiceImpl.java)**：处理用户实体 CRUD、密码重置、偏好序列化及事务后会话吊销。
- **[PasswordService.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/PasswordService.java)**：管理密码策略校验、BCrypt 编码、SHA-256 预哈希及基于时间常数的比对。
- **[SaTokenConfig.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenConfig.java)**：向 Spring MVC 注册双拦截器管线，并配置过滤路径。
- **[SaTokenStpInterfaceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenStpInterfaceImpl.java)**：实现 `StpInterface`，以非缓存方式实时查询用户的当前角色。
- **[UserContextInterceptor.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/interceptor/UserContextInterceptor.java)**：解析令牌对应的用户实体，将模型实例写入 `UserContext`。
- **[UserContext.java](../../backend/documind-L0-foundation/src/main/java/com/documind/foundation/context/UserContext.java)**：封装 `TransmittableThreadLocal` 的静态访问入口。

---

## 三、 凭据安全与认证生命周期

### 1. 密码安全策略与长度规避
BCrypt 算法存在固有边界限制：当输入密钥长度超过 72 字节时，多余的字节会被算法静默截断。攻击者可利用该特性构造碰撞前缀。

[PasswordService.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/PasswordService.java) 采取了双重防御设计：
1. **输入参数硬性校验**：新密码必须满足字符数在 8 到 64 之间，且 UTF-8 编码后的物理字节长度不得超过 72 字节（`utf8(raw).length <= 72`）。
2. **兼容超长格式编码**：对于历史上超出 72 字节的密码，系统先计算 SHA-256 摘要（固定为 32 字节），再传入 BCrypt 生成密文，并使用 `{bcrypt-sha256}` 前缀标识存储。常规密码则使用 `{bcrypt}` 前缀标识。

```java
public boolean matches(String raw, String stored) {
    if (raw == null || stored == null) return false;
    try {
        if (stored.startsWith(BCRYPT)) {
            if (utf8(raw).length > 72) return false;
            return encoder.matches(raw, stored.substring(BCRYPT.length()));
        }
        if (stored.startsWith(LONG_LEGACY)) {
            return encoder.matches(DigestUtil.sha256Hex(raw), stored.substring(LONG_LEGACY.length()));
        }
        return MessageDigest.isEqual(utf8(raw), utf8(stored));
    } catch (IllegalArgumentException invalidHash) {
        return false;
    }
}
```

3. **时序攻击防御**：在匹配未加密的历史明文时，使用 `MessageDigest.isEqual(utf8(raw), utf8(stored))` 进行时间常数校验，防止比对耗时波动暴露密码特征。

### 2. 登录流程与就地密码升级
用户调用 `POST /auth/login` 时，系统在 [AuthServiceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/impl/AuthServiceImpl.java) 中执行以下原子操作：
1. **行锁查询**：通过 `selectOne(...last("FOR UPDATE"))` 获取用户记录，防止多请求并发修改或重置账户造成脏读。
2. **凭据核验**：调用 `passwords.matches(...)` 匹配密码。若失败，统一抛出不含细节特征的业务异常（"用户名或密码不正确"）。
3. **延迟透明升级**：若数据库字段未携带哈希前缀，说明记录仍为旧版格式。系统在校验通过的上下文中调用 `userMapper.upgradePassword(...)`，将原始密码编码后回写数据库，避免全量离线洗数据的停机风险。
4. **签发会话**：调用 `StpUtil.login(user.getId())` 建立会话，并生成包含令牌、角色和偏好设置的响应对象 `LoginVO`。

### 3. 会话注销
调用 `POST /auth/logout` 时，系统触发 `StpUtil.logout()`，Sa-Token 框架清除分布式缓存中对应的 Token 映射记录。

---

## 四、 双拦截器管线与上下文机制

所有进入业务控制器的 HTTP 请求均按序流经双层拦截器。

### 1. 第一层：SaInterceptor（登录态校验与协议放行）
配置于 [SaTokenConfig.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenConfig.java)。放行白名单包括 `/auth/**`、`/error` 和 `/health/live`。对于命中拦截的路径，处理逻辑如下：

1. **异步请求放行**：
   判断 `request.getDispatcherType() == DispatcherType.ASYNC`。DocuMind 使用 SSE 向客户端推流。在 Spring 异步分发模型中，请求完成首轮调度后会再次进入拦截器链。若不针对异步分发阶段放行，会导致重复查库及鉴权冲突。
2. **CORS 预检请求放行**：
   判断 `request.getMethod().equalsIgnoreCase("OPTIONS")`。浏览器的跨域预检请求不携带自定义授权头（Authorization）。若直接校验登录态会导致预检失败，因此预检请求予以直接放行。
3. **基础令牌校验**：
   执行 `StpUtil.checkLogin()`。若令牌不存在、已过期或格式错误，拦截器抛出 `NotLoginException`，由全局异常处理器拦截并映射为标准业务错误码。

### 2. 第二层：UserContextInterceptor（实体装配与清理）
位于 [UserContextInterceptor.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/interceptor/UserContextInterceptor.java)。由于前置拦截器已确保登录态有效，本拦截器直接调用 `StpUtil.getLoginIdAsString()` 获取用户标识并查询数据库：

1. **孤儿令牌防御**：
   若令牌有效但在数据库中查无记录（如用户在登录期间被管理员物理删除或逻辑删除），拦截器主动调用 `StpUtil.logout()` 销毁无效会话，并抛出 `UnauthenticatedException`，防止空实体流入下游导致空指针异常。
2. **上下文封装**：
   读取用户属性并实例化 `LoginUser`，调用 `UserContext.set(...)` 绑定至当前处理线程。
3. **上下文物理清理**：
   在 `afterCompletion` 回调方法中强制调用 `UserContext.clear()`。在基于工作线程复用（如 Tomcat 线程池）的容器中，此操作可防止线程复用导致的串号问题。

### 3. 基于 TransmittableThreadLocal 的跨线程传播
标准 `ThreadLocal` 仅限于当前线程访问。JDK 提供的 `InheritableThreadLocal` 仅支持在显式创建子线程时完成单次浅拷贝，对线程池任务提交场景无效。

DocuMind 在 [UserContext.java](../../backend/documind-L0-foundation/src/main/java/com/documind/foundation/context/UserContext.java) 中声明了静态变量：
```java
private static final TransmittableThreadLocal<LoginUser> CONTEXT = new TransmittableThreadLocal<>();
```

在 RAG 检索问答（`RagChatService`）与异步知识库切片处理中，主请求线程需要将任务派发至自定义的 `ThreadPoolTaskExecutor` 执行。TTL 可以在任务提交时捕获调用方上下文，并在工作线程执行时完成回放，确保异步代码安全调用 `UserContext.requireUser()`。

---

## 五、 角色权限模型（RBAC）与授权控制

DocuMind 实现了一套基于角色的精细化访问控制系统。

### 1. 角色定义
系统定义两类标准角色（见 [UserRole.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/enums/UserRole.java)）：
- `admin`：系统管理员，拥有用户管理、知识库配置、模型网关设置、意图决策树维护及图谱同步等全部权限。
- `user`：知识库终端用户，拥有知识库查看、会话发起、问答交互及个人中心维护权限。

### 2. 实时角色解析机制
为避免权限数据滞后，DocuMind 实现了 [SaTokenStpInterfaceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenStpInterfaceImpl.java)。每次鉴权触发时，框架调用 `getRoleList` 回调：

```java
@Override
public List<String> getRoleList(Object loginId, String loginType) {
    if (loginId == null) return Collections.emptyList();
    String loginIdStr = loginId.toString();
    if (!StrUtil.isNumeric(loginIdStr)) return Collections.emptyList();
    
    UserDO user = userMapper.selectById(loginIdStr);
    if (user == null || StrUtil.isBlank(user.getRole())) {
        return Collections.emptyList();
    }
    return List.of(user.getRole());
}
```

该实现不使用内存缓存，每一次权限断言都直接比对数据库最新状态。若用户被禁用或角色变更，下一次接口调用将立即受阻。

### 3. 多层授权防护
1. **控制器层**：敏感管理接口显式执行 `StpUtil.checkRole("admin")` 实施防护（例如用户创建、意图树修改、图谱配置等）。
2. **前端路由守卫**：客户端通过 `RequireAdmin`（[router.tsx](../../frontend/src/router.tsx)）拦截非管理员界面的访问，提升用户体验。

---

## 六、 数据一致性与事务控制机制

### 1. 事务提交后会话吊销（invalidateAfterCommit）
当用户密码发生修改、角色变更或账户被删除时，系统必须强制注销该用户的所有现有会话。

直接在业务方法中调用 `StpUtil.logout(id)` 存在一致性隐患：如果后续 SQL 执行失败触发事务回滚，用户的有效登录态却已被外部缓存清理。为此，[UserServiceImpl.java](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/impl/UserServiceImpl.java) 引入了事务同步管理器：

```java
private void invalidateAfterCommit(String id) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                StpUtil.logout(id);
            }
        });
    } else {
        StpUtil.logout(id);
    }
}
```
该机制保证仅在底层数据库成功 `COMMIT` 之后，才执行会话下线动作。

### 2. 业务变更审计集成
在用户修改资料、变更密码及账户删除的关键业务方法上，系统标注了 `@LogRecord` 注解，并通过 `BizChangeLogContext` 写入操作快照：

```java
@LogRecord(
    type = "USER", 
    subType = "UPDATE", 
    bizNo = BizChangeLogContext.BIZ_ID_EXPRESSION, 
    success = "更新个人资料", 
    fail = "更新个人资料失败", 
    extra = BizChangeLogContext.SNAPSHOT_EXPRESSION
)
```
审计日志模块自动捕获变更前后的实体状态，生成属性差异记录，防止账户操作不可溯源。

---

## 七、 数据结构与接口契约

### 1. 数据表定义（t_user）
`t_user` 表存储账户核心元数据与偏好配置：

| 字段名 | 类型 | 约束 | 说明 |
|---|---|---|---|
| `id` | `VARCHAR(64)` | PRIMARY KEY | 雪花算法生成的全局唯一主键 |
| `username` | `VARCHAR(64)` | NOT NULL, UNIQUE | 登录用户名 |
| `password` | `VARCHAR(255)` | NOT NULL | 带格式前缀的 BCrypt 密文或受保护明文 |
| `role` | `VARCHAR(32)` | NOT NULL | 角色标识：`admin` 或 `user` |
| `avatar` | `VARCHAR(512)` | NULL | 头像公开访问 URL |
| `avatar_key` | `VARCHAR(128)` | NULL | 对象存储内部 Object Key |
| `preferences` | `JSONB` | NULL | 用户客户端个性化配置（主题、问答布局等） |
| `create_time` | `TIMESTAMP` | NOT NULL | 记录创建时间 |
| `update_time` | `TIMESTAMP` | NOT NULL | 记录修改时间 |
| `deleted` | `INT2` | NOT NULL, DEFAULT 0 | 逻辑删除标记：0 正常，1 已删除 |

### 2. 核心接口汇总

#### 认证接口（无需登录态）
- `POST /api/documind/auth/login`：用户登录并签发会话令牌。
- `POST /api/documind/auth/logout`：注销当前会话令牌。

#### 个人中心接口（需已登录）
- `GET /api/documind/user/me`：获取当前登录用户的核心 Profile 与偏好数据。
- `PUT /api/documind/user/me`：修改当前用户的用户名与头像。
- `PUT /api/documind/user/password`：验证旧密码后更新为新密码。
- `PUT /api/documind/user/preferences`：更新用户个性化配置，按 JSONB 结构持久化。

#### 管理员接口（需 admin 角色）
- `GET /api/documind/users`：分页检索系统用户，支持关键字模糊匹配。
- `POST /api/documind/users`：创建新账户并指定初始角色。
- `PUT /api/documind/users/{id}`：修改指定账户资料、角色或密码。
- `DELETE /api/documind/users/{id}`：逻辑删除指定用户并注销其所有活动会话。
