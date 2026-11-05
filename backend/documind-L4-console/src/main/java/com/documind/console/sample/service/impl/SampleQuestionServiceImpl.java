/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.documind.console.sample.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mzt.logapi.starter.annotation.LogRecord;
import com.documind.foundation.constants.BizChangeBizType;
import com.documind.foundation.constants.BizChangeOperationType;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.console.sample.controller.request.SampleQuestionCreateRequest;
import com.documind.console.sample.controller.request.SampleQuestionPageRequest;
import com.documind.console.sample.controller.request.SampleQuestionUpdateRequest;
import com.documind.console.sample.controller.vo.SampleQuestionVO;
import com.documind.console.sample.dao.entity.SampleQuestionDO;
import com.documind.console.sample.dao.mapper.SampleQuestionMapper;
import com.documind.console.sample.service.SampleQuestionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
@RequiredArgsConstructor
public class SampleQuestionServiceImpl implements SampleQuestionService {

    /** 随机取数的条数上限，防调用方要一个大数把整表捞走 */
    private static final int MAX_LIMIT = 20;

    private final SampleQuestionMapper sampleQuestionMapper;
    private final BizChangeLogContext bizChangeLogContext;

    @Override
    @LogRecord(
            success = "创建示例问题：{{#requestParam.question}}",
            fail = "创建示例问题失败：{{#_errorMsg}}",
            type = BizChangeBizType.SAMPLE_QUESTION,
            subType = BizChangeOperationType.CREATE,
            bizNo = BizChangeLogContext.BIZ_ID_EXPRESSION,
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public String create(SampleQuestionCreateRequest requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("请求不能为空"));
        String question = StrUtil.trimToNull(requestParam.getQuestion());
        Assert.notBlank(question, () -> new ClientException("示例问题内容不能为空"));

        SampleQuestionDO record = SampleQuestionDO.builder()
                .title(StrUtil.trimToNull(requestParam.getTitle()))
                .description(StrUtil.trimToNull(requestParam.getDescription()))
                .question(question)
                .build();
        validateFields(record);
        sampleQuestionMapper.insert(record);
        bizChangeLogContext.put(String.valueOf(record.getId()), null, record);
        return String.valueOf(record.getId());
    }

    @Override
    @LogRecord(
            success = "更新示例问题：{{#id}}",
            fail = "更新示例问题失败：{{#_errorMsg}}",
            type = BizChangeBizType.SAMPLE_QUESTION,
            subType = BizChangeOperationType.UPDATE,
            bizNo = "{{#id}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void update(String id, SampleQuestionUpdateRequest requestParam) {
        Assert.notNull(requestParam, () -> new ClientException("请求不能为空"));
        SampleQuestionDO record = loadById(id);
        SampleQuestionDO before = BeanUtil.copyProperties(record, SampleQuestionDO.class);

        if (requestParam.getQuestion() != null) {
            String question = StrUtil.trimToNull(requestParam.getQuestion());
            Assert.notBlank(question, () -> new ClientException("示例问题内容不能为空"));
            record.setQuestion(question);
        }
        if (requestParam.getTitle() != null) {
            record.setTitle(StrUtil.trimToNull(requestParam.getTitle()));
        }
        if (requestParam.getDescription() != null) {
            record.setDescription(StrUtil.trimToNull(requestParam.getDescription()));
        }

        validateFields(record);
        sampleQuestionMapper.updateById(record);
        bizChangeLogContext.put(id, before, sampleQuestionMapper.selectById(id));
    }

    @Override
    @LogRecord(
            success = "删除示例问题：{{#id}}",
            fail = "删除示例问题失败：{{#_errorMsg}}",
            type = BizChangeBizType.SAMPLE_QUESTION,
            subType = BizChangeOperationType.DELETE,
            bizNo = "{{#id}}",
            extra = BizChangeLogContext.SNAPSHOT_EXPRESSION,
            condition = BizChangeLogContext.RECORD_CONDITION
    )
    public void delete(String id) {
        SampleQuestionDO record = loadById(id);
        SampleQuestionDO before = BeanUtil.copyProperties(record, SampleQuestionDO.class);
        sampleQuestionMapper.deleteById(record.getId());
        bizChangeLogContext.put(id, before, null);
    }

    @Override
    public SampleQuestionVO queryById(String id) {
        SampleQuestionDO record = loadById(id);
        return toVO(record);
    }

    @Override
    public IPage<SampleQuestionVO> pageQuery(SampleQuestionPageRequest requestParam) {
        if (requestParam.getCurrent() < 1 || requestParam.getSize() < 1 || requestParam.getSize() > 100 || (requestParam.getCurrent() - 1) > Integer.MAX_VALUE / requestParam.getSize()) throw new ClientException("分页参数无效");
        String keyword = StrUtil.trimToNull(requestParam.getKeyword());
        Page<SampleQuestionDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<SampleQuestionDO> result = sampleQuestionMapper.selectPage(
                page,
                Wrappers.lambdaQuery(SampleQuestionDO.class)
                        .eq(SampleQuestionDO::getDeleted, 0)
                        .and(StrUtil.isNotBlank(keyword), wrapper -> wrapper
                                .like(SampleQuestionDO::getTitle, keyword)
                                .or()
                                .like(SampleQuestionDO::getDescription, keyword)
                                .or()
                                .like(SampleQuestionDO::getQuestion, keyword))
                        .orderByDesc(SampleQuestionDO::getUpdateTime)
        );
        return result.convert(this::toVO);
    }

    @Override
    public List<SampleQuestionVO> listRandomQuestions(int limit) {
        int size = Math.min(Math.max(limit, 1), MAX_LIMIT);
        List<SampleQuestionDO> records = sampleQuestionMapper.selectList(
                Wrappers.lambdaQuery(SampleQuestionDO.class)
                        .eq(SampleQuestionDO::getDeleted, 0)
                        .last("ORDER BY RANDOM() LIMIT " + size)
        );
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream()
                .map(this::toVO)
                .toList();
    }

    private void validateFields(SampleQuestionDO record) {
        if (record.getQuestion() == null || record.getQuestion().isBlank() || record.getQuestion().length() > 255
            || (record.getTitle() != null && record.getTitle().length() > 64)
            || (record.getDescription() != null && record.getDescription().length() > 255)) throw new ClientException("样例问题内容须为 1～255 字符，标题最多 64 字符、描述最多 255 字符");
    }

    private SampleQuestionDO loadById(String id) {
        SampleQuestionDO record = sampleQuestionMapper.selectOne(
                Wrappers.lambdaQuery(SampleQuestionDO.class)
                        .eq(SampleQuestionDO::getId, id)
                        .eq(SampleQuestionDO::getDeleted, 0)
        );
        Assert.notNull(record, () -> new ClientException("示例问题不存在"));
        return record;
    }

    private SampleQuestionVO toVO(SampleQuestionDO record) {
        return SampleQuestionVO.builder()
                .id(String.valueOf(record.getId()))
                .title(record.getTitle())
                .description(record.getDescription())
                .question(record.getQuestion())
                .createTime(record.getCreateTime())
                .updateTime(record.getUpdateTime())
                .build();
    }
}
