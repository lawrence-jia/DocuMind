package com.documind.kb.service.impl;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeLogContext;


import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.kb.controller.dto.KnowledgeChunkBatchRequest;
import com.documind.kb.controller.dto.KnowledgeChunkCreateRequest;
import com.documind.kb.controller.dto.KnowledgeChunkPageRequest;
import com.documind.kb.controller.dto.KnowledgeChunkUpdateRequest;
import com.documind.kb.controller.vo.KnowledgeChunkVO;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.enums.DocumentStatus;
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.LinkedHashMap;

/**
 * 知识库分块管理：连接管理后台的人工操作与分块正文、向量索引的同步维护。
 *
 * <p>一个有效分块分别保存在关系表 t_knowledge_chunk 与向量表 t_knowledge_vector 中，
 * 两者沿用相同的 chunkId。修改正文必须重新计算 embedding，单改正文或向量表的 content
 * 都不能让旧向量自动表达新语义。
 *
 * <p>启停只修改可见性标记，保留向量且不调用模型；查询统一关联文档、分块启停状态过滤。
 * 新增和编辑（包括禁用块编辑）同步生成向量，避免再次启用时使用陈旧索引。
 * 删除才物理清理向量，启停不能复用删除入口。
 *
 * <p>KB-01 的新增、编辑采用三个阶段：
 * <ol>
 *   <li>读取当前数据作为比较基线，校验归属和文档状态；此时不持有行锁。</li>
 *   <li>在数据库事务外计算向量，避免慢速模型请求长期占用数据库连接和锁。</li>
 *   <li>开启短事务，锁定并复查相关记录，再共同写入正文、向量和必要的文档计数。</li>
 * </ol>
 *
 * <p>入口的 NOT_SUPPORTED 需要经过 Spring 事务代理才生效：挂起调用方已有事务，
 * 内部 TransactionTemplate 随后独立开启写事务。因此这里的写入不随调用方外层事务回滚。
 * 本地原子性依赖 MyBatis 与 JdbcTemplate 共用同一 DataSource 和事务管理器；
 * 将来接入外部向量数据库时，需要另外设计补偿，不能依赖此处事务回滚外部服务。
 *
 * <p>图谱沿用整文级一致性：人工单块新增/编辑/删除与启停不单独同步 LightRAG，
 * 需重新整文处理或显式整文回填才刷新。尤其 create 中的 indexDocumentChunks 仅是
 * 单块向量插入，不代表整文发布，不能在向量接口上无差别织入图谱同步。
 *
 * <p>人工维护与任务领取/发布统一先锁文档。运行中的任务阻止人工维护；模型计算后的复查还
 * 比较 chunkVersion，防止一轮任务结束后状态恢复相同、旧的人工计算结果继续写入。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeChunkServiceImpl implements KnowledgeChunkService {
    private final BizChangeLogContext audit;

    private final KnowledgeChunkMapper chunkMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    // 人工维护必须同步索引：缺少向量服务时启动失败，不能悄悄跳过后返回成功。
    private final VectorStoreService vectorStoreService;
    // 计算向量并校验模型响应条数、非空结果及预期维度；本类不直接处理模型 HTTP 协议。
    private final ChunkEmbeddingService chunkEmbeddingService;
    private final RagVectorProperties ragVectorProperties;
    // 与 Mapper、向量仓储共用的数据源事务管理器，供短事务编排使用。
    private final PlatformTransactionManager transactionManager;

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<KnowledgeChunkVO> pageQuery(String docId, KnowledgeChunkPageRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        LambdaQueryWrapper<KnowledgeChunkDO> queryWrapper = servingChunks(documentDO)
                .eq(requestParam.getEnabled() != null, KnowledgeChunkDO::getEnabled, requestParam.getEnabled())
                .orderByAsc(KnowledgeChunkDO::getChunkIndex);

        long size = Math.min(200L, Math.max(1L, requestParam.getSize()));
        Page<KnowledgeChunkDO> page = new Page<>(requestParam.getCurrent(), size);
        IPage<KnowledgeChunkDO> result = chunkMapper.selectPage(page, queryWrapper);
        return result.convert(each -> BeanUtil.toBean(each, KnowledgeChunkVO.class));
    }

    /**
     * 管理员新增分块：对应 POST /knowledge-base/docs/{docId}/chunks。
     *
     * <p>先校验并生成稳定 ID、计算正文向量，再在行锁保护下确定最终序号。
     * 分块插入、向量插入和文档 chunk_count 加一必须一起提交；任一步抛出运行时异常，
     * TransactionTemplate 都会回滚本次事务，避免页面显示了一个没有向量的新块。
     *
     * @param docId 分块所属文档，由前端路径参数传入
     * @param requestParam 正文、可选序号和可选分块 ID
     * @return 提交成功后的分块信息
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_CHUNK", subType="CREATE", bizNo="{{#_ret.id}}", success="创建分块", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public KnowledgeChunkVO create(String docId, KnowledgeChunkCreateRequest requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("新增参数不能为空"));
        validateContent(requestParam.getContent());
        if (requestParam.getIndex() != null && requestParam.getIndex() < 0) {
            throw new ClientException("分块序号不能小于 0");
        }
        // 向量化之前就确定 ID，保证后续关系表主键与向量表主键一致。
        // 不等 Mapper 插入时再生成 ID；数据库列长为 VARCHAR(20)，这里同步做边界检查。
        String chunkId = requestParam.getChunkId();
        if (chunkId == null) {
            chunkId = IdUtil.getSnowflakeNextIdStr();
        }
        if (chunkId.isBlank() || chunkId.length() > 20) {
            throw new ClientException("分块 ID 必须为 1 到 20 个字符");
        }
        // 第一阶段：只读基线，不上锁。模型计算期间别人仍可操作，写事务中必须复查。
        Context before = context(docId, false);
        validateDocumentEnabledForChunkEnable(before.document(), true);
        // 未指定序号时先用 0 组装模型输入；当前向量只由正文计算，序号属于元数据。
        // 最终序号会在写事务内确定，不需要为序号变化重复请求模型。
        KnowledgeChunkDO draft = KnowledgeChunkDO.builder()
                .id(chunkId).kbId(before.document().getKbId()).docId(docId)
                .chunkIndex(requestParam.getIndex() == null ? 0 : requestParam.getIndex())
                .content(requestParam.getContent()).chunkType("text").contextHeader("").sourceLocators("[]").enabled(1)
                .createdBy(UserContext.getUsername()).updatedBy(UserContext.getUsername())
                .deleted(0).build();
        fillContentStats(draft);
        // 第二阶段：模型调用没有数据库事务；失败时还没写任何业务数据。
        VectorChunk prepared = embed(before, draft);

        // 第三阶段：从这里才开始数据库写事务，异常会阻止 execute 返回结果。
        return transaction().execute(status -> {
            Context current = recheckContext(before);
            // 文档行锁串行化人工新增，避免两个请求同时读取同一个 max(index)。
            KnowledgeChunkDO latest = chunkMapper.selectOne(servingChunks(current.document())
                    .orderByDesc(KnowledgeChunkDO::getChunkIndex).last("LIMIT 1"));
            int index = draft.getChunkIndex();
            if (requestParam.getIndex() == null) {
                if (latest != null && latest.getChunkIndex() == Integer.MAX_VALUE) {
                    throw new ClientException("分块序号已达到上限");
                }
                index = latest == null ? 0 : latest.getChunkIndex() + 1;
            }
            // 显式序号和自动分配序号都做冲突检查。这里限制的是同文档的有效分块，
            // MyBatis-Plus 的 @TableLogic 会自动排除已逻辑删除的记录。
            if (chunkMapper.selectCount(servingChunks(current.document())
                    .eq(KnowledgeChunkDO::getChunkIndex, index)) > 0) {
                throw new ClientException("分块序号已存在，请刷新后重试");
            }
            draft.setChunkIndex(index);
            draft.setParseVersion(current.document().getPublishedParseVersion());
            requireUpdated(chunkMapper.insert(draft));
            // 使用最终序号重新组装元数据，复用刚才算好的向量数组。
            // 此处采用 INSERT；主键冲突直接失败，不能覆盖已存在的分块索引。
            if(!Boolean.FALSE.equals(current.kb().getVectorEnabled()))vectorStoreService.indexDocumentChunks(current.kb().getCollectionName(), docId,
                    List.of(vector(draft, current.document(), prepared)));
            // SQL 原子递增，避免先读计数再写回造成丢失更新；兼容历史 NULL 计数。
            requireUpdated(documentMapper.update(Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                    .eq(KnowledgeDocumentDO::getId, docId)
                    .setSql("chunk_count = COALESCE(chunk_count, 0) + 1")));
            audit.put(draft.getId(), null, draft);
            return BeanUtil.toBean(draft, KnowledgeChunkVO.class);
        });
    }

    /**
     * 管理员编辑正文：对应 PUT /knowledge-base/docs/{docId}/chunks/{chunkId}。
     *
     * <p>复制读取到的记录作为草稿，保留原始记录供并发复查使用；不能直接修改快照，
     * 否则复查时比较的是新正文而非计算之前的正文。
     * 禁用块、禁用文档下的块也同步更新向量，检索可见性由查询过滤决定，启用时不再重算。
     * 即使提交正文未变化，也会重建向量，作为历史缺失或陈旧索引的显式修复入口。
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_CHUNK", subType="UPDATE", bizNo="{{#chunkId}}", success="修改分块", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void update(String docId, String chunkId, KnowledgeChunkUpdateRequest requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("修改参数不能为空"));
        validateContent(requestParam.getContent());
        Context before = context(docId, false);
        KnowledgeChunkDO snapshot = chunk(before.document(), chunkId, false);
        if("parent_text".equals(snapshot.getChunkType()))throw new ClientException("父块随文档生成，请编辑文本子块或重新分块");
        KnowledgeChunkDO draft = BeanUtil.copyProperties(snapshot, KnowledgeChunkDO.class);
        draft.setContent(requestParam.getContent());
        if(!Objects.equals(snapshot.getContent(),requestParam.getContent())){draft.setSourceLocators("[]");draft.setContextHeader("");draft.setContextBody("");}
        fillContentStats(draft);
        // 正文和向量始终同步；是否启用不影响索引新鲜度，只影响检索能否返回这个块。
        // 模型不可用时编辑失败且原数据保留，不能先保存正文再假装索引已更新。
        VectorChunk prepared = embed(before, draft);
        transaction().executeWithoutResult(status -> {
            Context current = recheckContext(before);
            // 重新读取并锁定当前块：如果模型计算期间正文、启停状态等变了，拒绝旧结果。
            KnowledgeChunkDO row = recheckChunk(current.document(), snapshot);
            row.setContent(draft.getContent());
            row.setIndexContent(draft.getIndexContent());
            row.setContextBody(draft.getContextBody());
            if(!Objects.equals(snapshot.getContent(),draft.getContent())){row.setSourceLocators("[]");row.setStartOffset(null);row.setEndOffset(null);row.setContextHeader("");}
            fillContentStats(row);
            row.setUpdatedBy(UserContext.getUsername());
            requireUpdated(chunkMapper.updateById(row));
            audit.put(chunkId, snapshot, row);
            if(!Boolean.FALSE.equals(current.kb().getVectorEnabled()))vectorStoreService.updateChunk(current.kb().getCollectionName(), docId,
                    vector(row, current.document(), prepared));
        });
    }

    /**
     * 删除不需要调用模型，继续使用声明式事务。
     * Mapper 按 @TableLogic 逻辑删除正文，向量则物理删除；两者和计数更新共同回滚。
     * 这是既有删除入口，本次主要验证其在向量删除失败时仍具备回滚能力。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    @LogRecord(type="KNOWLEDGE_CHUNK", subType="DELETE", bizNo="{{#chunkId}}", success="删除分块", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void delete(String docId, String chunkId) {
        Context current = context(docId, true);
        KnowledgeChunkDO chunkDO = chunk(current.document(), chunkId, true);
        KnowledgeBaseDO kbDO = current.kb();
        if("parent_text".equals(chunkDO.getChunkType()))throw new ClientException("父块随文档生成，请删除文本子块或重新分块");

        audit.put(chunkId, chunkDO, null);
        chunkMapper.deleteById(chunkId);

        documentMapper.update(Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getId, docId)
                .setSql("chunk_count = CASE WHEN chunk_count > 0 THEN chunk_count - 1 ELSE 0 END"));

        log.info("删除 Chunk 成功, kbId={}, docId={}, chunkId={}", current.document().getKbId(), docId, chunkId);

        vectorStoreService.deleteChunkById(kbDO.getCollectionName(), chunkId);
    }

    /** 单块启停复用批量内部流程，避免两套实现的校验、事务和向量行为逐渐不一致。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_CHUNK", subType="TOGGLE", bizNo="{{#chunkId}}", success="切换启停：分块", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void enableChunk(String docId, String chunkId, boolean enabled) {
        toggle(docId, List.of(requireChunkId(chunkId)), enabled);
    }

    /**
     * 批量启停：先去重和排序，再执行整批操作。500 条限制按去重后的有效目标数判断。
     * 排序保证同一组块以稳定顺序获取锁，降低交叉批量操作产生死锁的机会。
     * 最终语义是整批状态更新成功或整批回滚；启停不读取、生成或删除向量。
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @LogRecord(type="KNOWLEDGE_CHUNK", subType="TOGGLE", bizNo="{{#docId}}", success="切换启停：分块", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public void batchToggleEnabled(String docId, KnowledgeChunkBatchRequest requestParam, boolean enabled) {
        if (requestParam == null || CollUtil.isEmpty(requestParam.getChunkIds())) {
            throw new ClientException("请指定需要操作的 Chunk");
        }
        // 去重后限制目标数量；同一个块只计算、更新一次。
        List<String> ids = requestParam.getChunkIds().stream()
                .map(this::requireChunkId).distinct().sorted().toList();
        if (ids.size() > 500) {
            throw new ClientException("单次批量操作 Chunk 数量不能超过 500");
        }
        toggle(docId, ids, enabled);
    }

    /**
     * 单条/批量启停共用的纯状态事务。
     *
     * <p>保留已有向量，启停不调用模型，即使模型服务不可用也能切换状态。
     * 文档总开关与分块个人开关独立：文档禁用时仍可调整个人选择，检索同时检查两个开关。
     * 历史缺失索引不会在这里隐式重算；需要显式保存正文以重建（原文不变也可）。
     */
    private void toggle(String docId, List<String> ids, boolean targetEnabled) {
        transaction().executeWithoutResult(status -> {
            // 整个流程短且不调用模型，直接在事务内按文档→知识库→分块顺序锁定。
            Context current = context(docId, true);
            List<KnowledgeChunkDO> rows = ids.stream().map(id -> chunk(current.document(), id, true)).toList();
            var before = rows.stream().map(row -> BeanUtil.copyProperties(row, KnowledgeChunkDO.class)).toList();
            audit.put(docId, before, rows.stream().map(row -> java.util.Map.of("id", row.getId(), "enabled", targetEnabled ? 1 : 0)).toList());
            for (KnowledgeChunkDO row : rows) {
                int target = targetEnabled ? 1 : 0;
                if (Objects.equals(row.getEnabled(), target)) continue;
                row.setEnabled(target);
                row.setUpdatedBy(UserContext.getUsername());
                requireUpdated(chunkMapper.updateById(row));
            }
        });
    }

    /**
     * 编程式事务仅包住写回调，正常返回时提交，运行时异常向外传播并回滚。
     * 配合入口 NOT_SUPPORTED，模型调用不会意外加入调用方已有的数据库事务。
     */
    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * 读取“文档 + 知识库”上下文，统一检查文档存在性、运行状态及模型配置。
     *
     * @param lock false 用于事务外只读基线；true 仅在写事务内使用 FOR UPDATE
     *             锁住返回行，锁一直保留到事务提交/回滚。人工维护写路径按
     *             文档 → 知识库 → 分块顺序加锁；锁不会自动覆盖尚未遵守此协议的异步任务。
     */
    private Context context(String docId, boolean lock) {
        var docQuery = Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getId, docId);
        if (lock) docQuery.last("FOR UPDATE");
        KnowledgeDocumentDO document = documentMapper.selectOne(docQuery);
        Assert.notNull(document, () -> new ClientException("文档不存在"));
        if (("running".equals(document.getStatus())||"finalizing".equals(document.getStatus()))) {
            throw new ClientException("文档正在分块处理中，暂不支持维护 Chunk");
        }
        var kbQuery = Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .eq(KnowledgeBaseDO::getId, document.getKbId());
        if (lock) kbQuery.last("FOR UPDATE");
        KnowledgeBaseDO kb = knowledgeBaseMapper.selectOne(kbQuery);
        Assert.notNull(kb, () -> new ClientException("知识库不存在"));
        if (kb.getCollectionName() == null || kb.getCollectionName().isBlank()
                || !Boolean.FALSE.equals(kb.getVectorEnabled()) && (kb.getEmbeddingModel() == null || kb.getEmbeddingModel().isBlank())) {
            throw new ServiceException("知识库缺少向量空间或 Embedding 模型配置");
        }
        return new Context(document, kb);
    }

    /**
     * 检查计算向量时依据的文档/模型配置是否仍有效。
     * 文档可能被禁用、进入分块状态，或者切换模型与空间；这些变化都会使旧计算结果不再适用。
     * chunkVersion 检查任务/配置版本，updateTime 额外检测其他文档修改。
     */
    private Context recheckContext(Context before) {
        Context current = context(before.document().getId(), true);
        if (!Objects.equals(current.document().getChunkVersion(), before.document().getChunkVersion())
                || !Objects.equals(current.document().getPublishedParseVersion(), before.document().getPublishedParseVersion())
                || !Objects.equals(current.document().getKbId(), before.document().getKbId())
                || !Objects.equals(current.document().getEnabled(), before.document().getEnabled())
                || !Objects.equals(current.document().getStatus(), before.document().getStatus())
                || !Objects.equals(current.document().getUpdateTime(), before.document().getUpdateTime())
                || !Objects.equals(current.kb().getEmbeddingModel(), before.kb().getEmbeddingModel())
                || Boolean.FALSE.equals(current.kb().getVectorEnabled()) != Boolean.FALSE.equals(before.kb().getVectorEnabled())
                || !Objects.equals(current.kb().getCollectionName(), before.kb().getCollectionName())) {
            throw new ClientException("文档或模型配置已变化，请刷新后重试");
        }
        return current;
    }

    private LambdaQueryWrapper<KnowledgeChunkDO> servingChunks(KnowledgeDocumentDO document) {
        return Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                .eq(KnowledgeChunkDO::getDocId, document.getId())
                .eq(KnowledgeChunkDO::getPublished, true)
                .eq(KnowledgeChunkDO::getParseVersion, document.getPublishedParseVersion());
    }

    /**
     * 同时以块 ID 和文档 ID 查询，防止路径中的 docId 与实际归属不符。
     * @TableLogic 自动过滤已删除块；写阶段 FOR UPDATE 防止复查完成后又被并发修改。
     */
    private KnowledgeChunkDO chunk(KnowledgeDocumentDO document, String chunkId, boolean lock) {
        var query = servingChunks(document).eq(KnowledgeChunkDO::getId, requireChunkId(chunkId));
        if (lock) query.last("FOR UPDATE");
        KnowledgeChunkDO row = chunkMapper.selectOne(query);
        Assert.notNull(row, () -> new ClientException("Chunk 不存在或不属于该文档"));
        return row;
    }

    /**
     * 在锁定的最新记录与计算前记录之间做比较，检测“读完后、写入前”的并发变化。
     * 不只比较时间戳：时间精度有限，正文、状态、序号和归属也要直接比较。
     * Chunk 本身的字段复查与文档 chunkVersion 共同阻止陈旧计算结果写入。
     */
    private KnowledgeChunkDO recheckChunk(KnowledgeDocumentDO document, KnowledgeChunkDO before) {
        KnowledgeChunkDO row = chunk(document, before.getId(), true);
        if (!Objects.equals(row.getContent(), before.getContent())
                || !Objects.equals(row.getEnabled(), before.getEnabled())
                || !Objects.equals(row.getChunkIndex(), before.getChunkIndex())
                || !Objects.equals(row.getKbId(), before.getKbId())
                || !Objects.equals(row.getUpdateTime(), before.getUpdateTime())) {
            throw new ClientException("Chunk 已被其他操作修改，请刷新后重试");
        }
        return row;
    }

    /**
     * 唯一的人工维护向量计算入口：统一选择所属知识库的模型与部署配置中的预期维度。
     * ChunkEmbeddingService 负责结果条数及维度校验，本方法不执行数据库写入。
     * embeddingText 统一使用文档标题、ContextHeader 与原文；向量表的 content 始终保留原文。
     */
    private VectorChunk embed(Context context, KnowledgeChunkDO row) {
        row.buildIndexContent(context.document().getDocName());
        if (Boolean.FALSE.equals(context.kb().getVectorEnabled())) return null;
        var item = new ChunkEmbeddingService.ChunkItem(row.getId(), row.getChunkIndex(), row.getContent(),
                metadata(row, context.document()), row.embeddingContent());
        return chunkEmbeddingService.embedChunks(List.of(item), context.kb().getEmbeddingModel(),
                ragVectorProperties.getDimension()).get(0);
    }

    /** 以写入时的正文和序号更新索引元数据，保留向量所属的模型空间。 */
    private VectorChunk vector(KnowledgeChunkDO row, KnowledgeDocumentDO doc, VectorChunk prepared) {
        Map<String, Object> meta = new LinkedHashMap<>(prepared.metadata());
        meta.putAll(metadata(row, doc));
        return new VectorChunk(row.getId(), row.getChunkIndex(), row.getContent(), meta, prepared.embedding());
    }

    /**
     * 与文档自动分块保持一致的 snake_case 元数据，用于后续按来源过滤和引用展示。
     * 归属信息来自已校验的文档，不信任前端提供的任意 kb_id/doc_id。
     */
    private Map<String, Object> metadata(KnowledgeChunkDO row, KnowledgeDocumentDO doc) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("kb_id", doc.getKbId());
        metadata.put("doc_id", doc.getId());
        metadata.put("chunk_index", row.getChunkIndex());
        if (doc.getDocName() != null) metadata.put("doc_name", doc.getDocName());
        return metadata;
    }

    /** 正文变化时统一重算 Hash、字符数与估算 Token 数；Hash 本身不具有生成向量的作用。 */
    private void fillContentStats(KnowledgeChunkDO row) {
        row.setContentHash(SecureUtil.sha256(row.getContent()));
        row.setCharCount(row.getContent().codePointCount(0,row.getContent().length()));
        row.setTokenCount(estimateTokenCount(row.getContent()));
    }

    /** 拒绝 null、空串和纯空白；保留正文原貌，不在这里强制 trim 或清洗。 */
    private void validateContent(String content) {
        Assert.notBlank(content, () -> new ClientException("Chunk 内容不能为空"));
    }

    /** 先过滤空 ID，再做去重/查询，避免将 null 误算成一个批量目标。 */
    private String requireChunkId(String id) {
        if (id == null || id.isBlank()) throw new ClientException("Chunk ID 不能为空");
        return id;
    }

    /** 目标单行写入必须确实影响一行；0 行不能继续返回“操作成功”。 */
    private void requireUpdated(int rows) {
        if (rows != 1) throw new ClientException("数据已变化，请刷新后重试");
    }

    /**
     * 关联保存两条读取结果，避免函数间分别传递模型、Collection 和文档信息导致错配。
     * record 只保证引用不可替换，DO 本身仍可变；作为计算前基线使用时不要修改其中对象。
     */
    private record Context(KnowledgeDocumentDO document, KnowledgeBaseDO kb) {}

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteByDocId(String docId) {
        if (docId == null) {
            return;
        }
        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunkDO>().eq(KnowledgeChunkDO::getDocId, docId));
        log.info("根据文档ID删除所有 Chunk, docId={}", docId);
    }

    private void validateDocumentEnabledForChunkEnable(KnowledgeDocumentDO documentDO, boolean enableChunk) {
        if (!enableChunk) {
            return;
        }
        if (!Integer.valueOf(1).equals(documentDO.getEnabled())) {
            throw new ClientException("文档未启用，无法启用 Chunk，请先启用文档");
        }
    }

    private int estimateTokenCount(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        // 中文约 1.5 字符 / token，英文约 4 字符 / token，综合取 2 字符 / token
        return Math.max(1, (int) Math.ceil(content.length() / 2.0));
    }
}
