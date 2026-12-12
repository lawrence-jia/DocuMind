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

package com.documind.repository.audit.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TBizChangeLogRecord;
import com.documind.repository.audit.dao.entity.BizChangeLogDO;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_BIZ_CHANGE_LOG;

@Repository
@RequiredArgsConstructor
public class BizChangeLogMapper {

    private final DSLContext dsl;

    public int insert(BizChangeLogDO record) {
        if (record.getId() == null) {
            record.setId(IdGenerator.nextIdStr());
        }
        if (record.getCreateTime() == null) {
            record.setCreateTime(new Date());
        }
        return dsl.insertInto(T_BIZ_CHANGE_LOG)
                .set(T_BIZ_CHANGE_LOG.ID, record.getId())
                .set(T_BIZ_CHANGE_LOG.BIZ_TYPE, record.getBizType())
                .set(T_BIZ_CHANGE_LOG.BIZ_ID, record.getBizId())
                .set(T_BIZ_CHANGE_LOG.OPERATION_TYPE, record.getOperationType())
                .set(T_BIZ_CHANGE_LOG.ACTION_DESC, record.getActionDesc())
                .set(T_BIZ_CHANGE_LOG.BEFORE_SNAPSHOT, JooqPgSupport.jsonb(record.getBeforeSnapshot()))
                .set(T_BIZ_CHANGE_LOG.AFTER_SNAPSHOT, JooqPgSupport.jsonb(record.getAfterSnapshot()))
                .set(T_BIZ_CHANGE_LOG.CHANGE_DIFF, JooqPgSupport.jsonb(record.getChangeDiff()))
                .set(T_BIZ_CHANGE_LOG.OPERATOR_ID, record.getOperatorId())
                .set(T_BIZ_CHANGE_LOG.OPERATOR_NAME, record.getOperatorName())
                .set(T_BIZ_CHANGE_LOG.OPERATOR_ROLE, record.getOperatorRole())
                .set(T_BIZ_CHANGE_LOG.SUCCESS, record.getSuccess())
                .set(T_BIZ_CHANGE_LOG.ERROR_MESSAGE, record.getErrorMessage())
                .set(T_BIZ_CHANGE_LOG.CLASS_NAME, record.getClassName())
                .set(T_BIZ_CHANGE_LOG.METHOD_NAME, record.getMethodName())
                .set(T_BIZ_CHANGE_LOG.IP, record.getIp())
                .set(T_BIZ_CHANGE_LOG.USER_AGENT, record.getUserAgent())
                .set(T_BIZ_CHANGE_LOG.CREATE_TIME, JooqPgSupport.toOffsetDateTime(record.getCreateTime()))
                .execute();
    }

    public BizChangeLogDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_BIZ_CHANGE_LOG)
                .where(T_BIZ_CHANGE_LOG.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public List<BizChangeLogDO> findRecentByBiz(String bizId, String bizType, String operationType, int limit) {
        Condition cond = T_BIZ_CHANGE_LOG.BIZ_ID.eq(bizId)
                .and(T_BIZ_CHANGE_LOG.BIZ_TYPE.eq(bizType));
        if (operationType != null) {
            cond = cond.and(T_BIZ_CHANGE_LOG.OPERATION_TYPE.eq(operationType));
        }
        return dsl.selectFrom(T_BIZ_CHANGE_LOG)
                .where(cond)
                .orderBy(T_BIZ_CHANGE_LOG.CREATE_TIME.desc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public PageResult<BizChangeLogDO> findPage(
            long current, long size,
            String bizType, String bizId, String operationType,
            String operatorId, String operatorName, Boolean success,
            Date beginTime, Date endTime) {
        Condition cond = buildFilterCondition(bizType, bizId, operationType, operatorId, operatorName, success, beginTime, endTime);
        Long total = dsl.selectCount().from(T_BIZ_CHANGE_LOG).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<BizChangeLogDO> records = dsl.selectFrom(T_BIZ_CHANGE_LOG)
                .where(cond)
                .orderBy(T_BIZ_CHANGE_LOG.CREATE_TIME.desc(), T_BIZ_CHANGE_LOG.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public List<BizChangeLogDO> findExportRows(
            String bizType, String bizId, String operationType,
            String operatorId, String operatorName, Boolean success,
            Date beginTime, Date endTime, int limit) {
        Condition cond = buildFilterCondition(bizType, bizId, operationType, operatorId, operatorName, success, beginTime, endTime);
        return dsl.select(
                        T_BIZ_CHANGE_LOG.ID,
                        T_BIZ_CHANGE_LOG.BIZ_TYPE,
                        T_BIZ_CHANGE_LOG.BIZ_ID,
                        T_BIZ_CHANGE_LOG.OPERATION_TYPE,
                        T_BIZ_CHANGE_LOG.ACTION_DESC,
                        T_BIZ_CHANGE_LOG.OPERATOR_NAME,
                        T_BIZ_CHANGE_LOG.OPERATOR_ROLE,
                        T_BIZ_CHANGE_LOG.SUCCESS,
                        T_BIZ_CHANGE_LOG.ERROR_MESSAGE,
                        T_BIZ_CHANGE_LOG.CREATE_TIME)
                .from(T_BIZ_CHANGE_LOG)
                .where(cond)
                .orderBy(T_BIZ_CHANGE_LOG.CREATE_TIME.desc(), T_BIZ_CHANGE_LOG.ID.desc())
                .limit(limit)
                .fetch(r -> BizChangeLogDO.builder()
                        .id(r.get(T_BIZ_CHANGE_LOG.ID))
                        .bizType(r.get(T_BIZ_CHANGE_LOG.BIZ_TYPE))
                        .bizId(r.get(T_BIZ_CHANGE_LOG.BIZ_ID))
                        .operationType(r.get(T_BIZ_CHANGE_LOG.OPERATION_TYPE))
                        .actionDesc(r.get(T_BIZ_CHANGE_LOG.ACTION_DESC))
                        .operatorName(r.get(T_BIZ_CHANGE_LOG.OPERATOR_NAME))
                        .operatorRole(r.get(T_BIZ_CHANGE_LOG.OPERATOR_ROLE))
                        .success(r.get(T_BIZ_CHANGE_LOG.SUCCESS))
                        .errorMessage(r.get(T_BIZ_CHANGE_LOG.ERROR_MESSAGE))
                        .createTime(JooqPgSupport.toDate(r.get(T_BIZ_CHANGE_LOG.CREATE_TIME)))
                        .build());
    }

    public int deleteExpiredBatch(Date cutoff) {
        OffsetDateTime cutoffTime = JooqPgSupport.toOffsetDateTime(cutoff);
        return dsl.deleteFrom(T_BIZ_CHANGE_LOG)
                .where(T_BIZ_CHANGE_LOG.ID.in(
                        dsl.select(T_BIZ_CHANGE_LOG.ID)
                                .from(T_BIZ_CHANGE_LOG)
                                .where(T_BIZ_CHANGE_LOG.CREATE_TIME.lt(cutoffTime))
                                .orderBy(T_BIZ_CHANGE_LOG.CREATE_TIME, T_BIZ_CHANGE_LOG.ID)
                                .limit(1000)
                                .forUpdate()
                                .skipLocked()))
                .execute();
    }

    private Condition buildFilterCondition(
            String bizType, String bizId, String operationType,
            String operatorId, String operatorName, Boolean success,
            Date beginTime, Date endTime) {
        List<Condition> conditions = new ArrayList<>();
        if (StringUtils.hasText(bizType)) {
            conditions.add(T_BIZ_CHANGE_LOG.BIZ_TYPE.eq(bizType));
        }
        if (StringUtils.hasText(bizId)) {
            conditions.add(T_BIZ_CHANGE_LOG.BIZ_ID.contains(bizId));
        }
        if (StringUtils.hasText(operationType)) {
            conditions.add(T_BIZ_CHANGE_LOG.OPERATION_TYPE.eq(operationType));
        }
        if (StringUtils.hasText(operatorId)) {
            conditions.add(T_BIZ_CHANGE_LOG.OPERATOR_ID.eq(operatorId));
        }
        if (StringUtils.hasText(operatorName)) {
            conditions.add(T_BIZ_CHANGE_LOG.OPERATOR_NAME.contains(operatorName));
        }
        if (success != null) {
            conditions.add(T_BIZ_CHANGE_LOG.SUCCESS.eq(success));
        }
        if (beginTime != null) {
            conditions.add(T_BIZ_CHANGE_LOG.CREATE_TIME.ge(JooqPgSupport.toOffsetDateTime(beginTime)));
        }
        if (endTime != null) {
            conditions.add(T_BIZ_CHANGE_LOG.CREATE_TIME.le(JooqPgSupport.toOffsetDateTime(endTime)));
        }
        return conditions.isEmpty() ? DSL.trueCondition() : DSL.and(conditions);
    }

    private BizChangeLogDO toDO(TBizChangeLogRecord r) {
        return BizChangeLogDO.builder()
                .id(r.getId())
                .bizType(r.getBizType())
                .bizId(r.getBizId())
                .operationType(r.getOperationType())
                .actionDesc(r.getActionDesc())
                .beforeSnapshot(JooqPgSupport.jsonbString(r.getBeforeSnapshot()))
                .afterSnapshot(JooqPgSupport.jsonbString(r.getAfterSnapshot()))
                .changeDiff(JooqPgSupport.jsonbString(r.getChangeDiff()))
                .operatorId(r.getOperatorId())
                .operatorName(r.getOperatorName())
                .operatorRole(r.getOperatorRole())
                .success(r.getSuccess())
                .errorMessage(r.getErrorMessage())
                .className(r.getClassName())
                .methodName(r.getMethodName())
                .ip(r.getIp())
                .userAgent(r.getUserAgent())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .build();
    }
}
