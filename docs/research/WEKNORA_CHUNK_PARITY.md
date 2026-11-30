# WeKnora 分块行为对齐与保留适配

这些差异有实际影响：它们会改变块数、边界、重叠、上下文和父子结构，进而改变召回粒度、索引体积、Embedding 成本及表格展示。差异不都代表错误，但不能据此声称两边逐行为等价。

本次以本地 WeKnora `cbdcebabf48c5ee2d6868b370326aa8341703f62` 为基准重写算法核，并使用运行 Go 源码得到的结果验证 Java。生产运行仍是 Java，不依赖 Go 服务。

## 已对齐的行为

| 项目 | 当前行为 |
| --- | --- |
| Token 预算 | `floor(tokenLimit × 语言字符比例 × 0.9)`；切分前钳位有效目标，再执行切分后预算；换行/空格优先的预算断点 |
| 未设置 TokenLimit | 不执行通用硬预算；7500 护栏按 Go 的 legacy 单元/合并路径执行，不强制套到所有 heading 结果 |
| recursive | 分隔符作为独立单元保留；下级分隔符耗尽后允许超目标单元，直到 legacy 的绝对护栏，或显式 Token 预算 |
| 重叠 | 段落 > 换行 > 句末；同优先级取最早候选，带 4 字符 lookbehind；跳过保护区内候选；URL 中孤立英文句号不当成句末 |
| heuristic 重叠 | 单独采用候选章节边界 / 前换行 / 原始目标的吸附规则，不与 recursive 共用简化算法 |
| 表格 | 移植 headerTracker，处理空列名、列数不匹配、相邻表、段落断行、表头重复与转义竖线 |
| 保护区 | 自适应算法核使用 Go 的同一组正则；归一化与历史兼容模式各自的保护不混入该算法核 |
| 配置 | 有效重叠最多有效块长一半；显式块长且省略 overlap 时保留 Go 的零重叠语义；空分隔符列表使用 Go 默认值 |
| 画像与标题 | 计入末尾空行、仅按 fenced code 排除画像行、区分围栏内容与分隔行、德语停用词、语言采样与标题面包屑 |
| 父子 | 对 Go 的完整展示正文进行子切分，再映射来源偏移；继承面包屑并执行子块预算；最后判断是否保留父块 |
| 索引正文 | 与 Go `Chunk.EmbeddingContent()` 对照，保留内部空白、去除正文两端空白、独立面包屑 |

例如 `tokenLimit=20, languages=["zh"], chunkSize=100`，实际字符预算为 **30**，不再是 34。`overlapSize=80` 在该有效块长下最多为 **15**。

另一例：一段 2000 字符且没有默认分隔符的正文，在 `chunkSize=512, tokenLimit=0` 下，Go 可以返回一个 2000 字符块；现在 Java 也如此。它可能被诊断为超目标，但作为最终 legacy 结果保留。目标块长不是硬上限。

## 按用户选择保留的原文契约

Go 的表格续块可能在 Content 前补入表头，该内容不占来源字符位置。DocuMind 保留更明确的数据分离：

- `content`：严格的原文切片，`end_offset - start_offset == Unicode 码点数`。
- `context_body`：仅当 Go 的展示正文与原文切片不同时保存其完整正文，包括补充表头；其他块为空字符串。
- `context_header`：标题面包屑。
- `index_content`：文档标题与 Go 等价的上下文正文，供向量 / 全文索引使用。

保存完整 `context_body`，而非只记一段前缀，是为了兼容标题合并后派生内容不只位于单一前缀的情形。它属于展示和索引材料，不参与来源偏移计算。

```mermaid
flowchart LR
    G[Go 等价算法核] --> C[原文 content 与来源区间]
    G --> B[独立 context_body 与 context_header]
    C --> S[重构原文 / 高亮 / SourceLocators]
    B --> I[展示 / Embedding / 全文索引]
    C --> I
```

因此，不能直接要求 DocuMind 的公共 `content` 与 Go 含合成表头的 `Content` 字节一致。应比较 `context_body` 非空时取它、否则取 `content` 的展示正文。该值、边界、面包屑和父子引用纳入 Go 对照测试。

人工改写原文会清空失效的派生正文、面包屑和原文定位，并重建索引，避免继续使用旧表头。

## 仍保留的产品适配

- 文档 API 省略 strategy 时仍默认 `auto`；算法核中空策略按 Go 进入 legacy。前端始终显式提交策略，二者不混用。
- API 对类型、长度和支持的语言做严格校验；不复制 Go 结构体对所有非法参数的容错。
- 历史 `fixed_size` / `structure_aware` 配置继续可读，属于兼容入口，不作为 Go 自适应策略参加等价比较。
- 诊断沿用 Java/Web 字段名、空数组表示与子层诊断扩展，不要求其 JSON 与 Go 字节一致。
- 比较前提是**相同的规范化 Markdown 和等价配置**，不是承诺不同解析器、随机资源 handle 的两个系统从同一 PDF 必然生成字节相同的完整产物。

## 验证方式

`WeKnoraParityTest` 使用真实 Go 算法生成的 133 组固定样本，比较块数、内容、Start/End、ContextHeader、ParentIndex、EmbeddingContent、策略链、回退理由与画像数值。另验证公共输出仍是原文切片，展示 / 索引正文可以还原 Go 的内容。

样本包含 Token / 语言组合、无分隔长段、超过 7500 的单元、大目标标题段、复杂表格、围栏、HTML、URL、Unicode 空白及混合文档。它证明这些样本通过，不构成对全部可能输入的形式化等价证明。

重新生成：

```sh
python3 scripts/generate-weknora-chunk-fixtures.py /path/to/WeKnora
mvn -f backend/pom.xml test -pl documind-L1-doc -am \
  -Dtest=WeKnoraParityTest -Dsurefire.failIfNoSpecifiedTests=false
```

生成器复制实际 chunker 源文件到临时 Go 模块，仅替换日志和未调用图片工具的依赖入口，不改切分算法；样本记录提交号与各源文件 SHA-256。普通 Maven 测试只读固定样本，不需要安装 Go。

业务验证使用独立 PostgreSQL：确认 `context_body` 能持久化并参与检索，向量表仍存原文，引用定位只指向原文，人工编辑会清除失效派生内容。新增 **V8** 迁移；没有修改已存在迁移的校验和，也没有迁移业务库或重建业务文档。

已有文档需重新分块，才会采用本次边界与预算规则。

本轮验证结果：133 组 Go 固定样本对照与配置归一化校验通过；常规后端套件 425 项通过、5 项环境用例跳过；另 3 项真实 Flyway 迁移验证通过。针对原文切片的 100 组混合 Markdown 校验继续通过。前端类型检查、生产构建、表格预览及上传浏览器流程通过；相关新组件使用兼容现有 ESLint 8 的临时配置检查通过。
