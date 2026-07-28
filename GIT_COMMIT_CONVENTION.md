# Git 提交规范

## 提交信息格式

```
<类型>[可选 范围]: <描述>

[可选 正文]

[可选 脚注]
```

## 类型说明

| 类型 | 描述 |
|------|------|
| `feat` | 新功能 |
| `fix` | 修复 bug |
| `docs` | 仅文档变更 |
| `style` | 代码格式（不影响代码含义） |
| `refactor` | 代码重构（既不是新功能也不是修复 bug） |
| `perf` | 性能优化 |
| `test` | 添加或修改测试 |
| `chore` | 构建过程或辅助工具变动 |
| `ci` | CI 配置相关 |
| `revert` | 回滚之前的提交 |

## 范围说明

- `core` - 核心功能
- `api` - API 接口
- `service` - 服务层
- `repository` - 数据访问层
- `util` - 工具类
- `config` - 配置相关
- `deps` - 依赖管理
- `test` - 测试相关

## 示例

### 简单提交

```
feat: 添加用户登录接口
fix: 修复密码加密问题
docs: 更新 README
```

### 带范围的提交

```
feat(api): 添加用户信息查询接口
fix(service): 修复订单服务空指针异常
refactor(repository): 重构用户数据访问层
```

### 带正文的提交

```
feat(api): 添加文件上传接口

- 支持 multipart/form-data 格式
- 添加文件大小限制验证
- 支持图片、文档、压缩包格式

Closes #123
```

## 提交信息要求

1. **标题行**：不超过 50 个字符
2. **空行**：标题行和正文之间必须有空行
3. **正文**：每行不超过 72 个字符，解释修改的原因和目的
4. **脚注**：包含 issue 编号、breaking change 说明等

## 提交信息原则

- 使用祈使句，如 "add"、"fix"、"update"，而不是 "added"、"fixed"、"updated"
- 首字母小写
- 标题行不加句号
- 描述清晰，避免模糊的词语

## 分支开发规范

### 分支命名规范

所有分支名称采用小写字母、数字和下划线，单词之间用下划线分隔：

```
<类型>[/<描述>]
```

### 主要分支（长期存在）

| 分支名 | 描述 |
|--------|------|
| `main` / `master` | 主分支，包含稳定可发布的代码 |
| `develop` | 开发分支，包含最新开发成果，用于集成测试 |

### 功能分支（临时分支）

| 分支类型 | 命名格式 | 描述 | 合并目标 |
|----------|----------|------|----------|
| 功能分支 | `feature/<feature_name>` | 开发新功能 | `develop` |
| 缺陷修复 | `bugfix/<bug_description>` | 修复 bug | `develop` |
| 热修复 | `hotfix/<fix_description>` | 紧急修复生产环境问题 | `main` + `develop` |
| 发布分支 | `release/<version>` | 准备发布版本 | `main` + `develop` |
| 文档分支 | `docs/<doc_description>` | 更新文档 | `develop` |
| 实验分支 | `experiment/<name>` | 实验性功能 | 开发完成后删除 |

### 分支命名示例

```
feature/user_authentication
bugfix/login_page_crash
hotfix/security_patch_v1.2
release/v1.0.0
docs/api_documentation_update
experiment/new_cache_mechanism
```

### 分支管理流程

#### 1. 功能开发流程

```
main ──────────────────────────────────────────────────────────►
      \
       develop ─────────────────────────────────────────────►
                \
                 feature/user_authentication ──────►
```

1. 从 `develop` 分支创建功能分支：`git checkout -b feature/user_authentication develop`
2. 在功能分支上进行开发和提交
3. 功能完成后，合并回 `develop`：`git checkout develop && git merge feature/user_authentication`
4. 删除功能分支：`git branch -d feature/user_authentication`

#### 2. 缺陷修复流程

```
main ──────────────────────────────────────────────────────────►
      \
       develop ─────────────────────────────────────────────►
                \
                 bugfix/login_page_crash ──────►
```

1. 从 `develop` 分支创建缺陷修复分支
2. 修复完成后合并回 `develop`
3. 删除缺陷修复分支

#### 3. 热修复流程（生产环境紧急修复）

```
main ──────────────────────────────────────────────────────────►
      \
       develop ─────────────────────────────────────────────►
                \
                 hotfix/security_patch ──────►
```

1. 从 `main` 分支创建热修复分支：`git checkout -b hotfix/security_patch main`
2. 修复完成后，合并回 `main` 并打版本标签
3. 同时合并回 `develop` 分支，保持代码同步
4. 删除热修复分支

#### 4. 发布流程

```
main ──────────────────────────────────────────────────────────►
      \
       develop ─────────────────────────────────────────────►
                \
                 release/v1.0.0 ──────►
```

1. 从 `develop` 分支创建发布分支：`git checkout -b release/v1.0.0 develop`
2. 在发布分支上进行 bug 修复和版本号调整
3. 发布准备就绪后，合并到 `main` 并打版本标签
4. 同时合并回 `develop`，删除发布分支

### 合并策略

| 策略 | 使用场景 | 命令 |
|------|----------|------|
| Merge Commit | 保留完整提交历史 | `git merge --no-ff` |
| Rebase | 保持线性历史，清理提交 | `git rebase develop` |
| Squash Merge | 将多个提交合并为一个 | `git merge --squash` |

**推荐实践**：
- `feature` 分支合并到 `develop`：使用 `--no-ff` 保留完整历史
- `hotfix` 和 `release` 分支：使用 `--no-ff` 并附带详细说明
- 个人开发分支可以使用 `rebase` 保持代码最新

### 分支生命周期规则

1. **功能分支**：功能合并后立即删除
2. **缺陷修复分支**：修复合并后立即删除
3. **热修复分支**：修复合并后立即删除
4. **发布分支**：发布完成后删除
5. **实验分支**：实验结束（无论成功与否）后删除

### 保护分支规则

对 `main` 和 `develop` 分支设置保护规则：

1. 禁止直接推送（Push）
2. 必须通过 Pull Request / Merge Request 合并
3. 合并前必须通过 CI/CD 检查
4. 合并前需要至少一名 reviewer 批准
5. 合并前必须解决所有代码审查意见

### 分支清理规范

定期清理已合并的临时分支：

```bash
# 删除已合并到 develop 的功能分支
git branch --merged develop | grep 'feature/' | xargs git branch -d

# 删除已合并到 develop 的缺陷修复分支
git branch --merged develop | grep 'bugfix/' | xargs git branch -d

# 清理远程已删除的本地分支引用
git fetch -p
```

建议每月至少执行一次分支清理。

---

## Breaking Changes

如果提交包含破坏性变更，在正文或脚注中标记：

```
BREAKING CHANGE: 用户接口参数变更

`/api/user` 接口现在需要认证 token，不再支持匿名访问。
```

或者使用脚注：

```
feat(api): 移除旧版用户接口

BREAKING CHANGE: /api/v1/user 已移除，请迁移到 /api/v2/user
```

## 关联 Issue

使用以下格式关联 issue：

- `Closes #123` - 关闭 issue
- `Fixes #456` - 修复 issue
- `Relates to #789` - 关联 issue

## 提交频率

- 保持提交小而专注
- 每个提交应该只做一件事
- 经常提交，不要堆积大量变更
- 提交前确保代码可以编译通过
