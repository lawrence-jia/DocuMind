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

package com.documind.app.audit.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.documind.app.audit.controller.request.BizChangeLogPageRequest;
import com.documind.app.audit.controller.vo.BizChangeLogVO;
import com.documind.app.audit.service.AuditCsv;
import com.documind.app.audit.service.BizChangeLogService;
import com.documind.foundation.database.PageResult;
import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.audit.dao.entity.BizChangeLogDO;
import com.documind.repository.audit.dao.mapper.BizChangeLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class BizChangeLogServiceImpl implements BizChangeLogService {

    private final BizChangeLogMapper bizChangeLogMapper;
    private final java.util.concurrent.Semaphore exportSlot = new java.util.concurrent.Semaphore(1);

    @Override
    public PageResult<BizChangeLogVO> page(BizChangeLogPageRequest requestParam) {
        if (requestParam.getCurrent() < 1 || requestParam.getSize() < 1 || requestParam.getSize() > 100
                || (requestParam.getCurrent() - 1) > Integer.MAX_VALUE / requestParam.getSize()) {
            throw new ClientException("分页参数无效");
        }
        validateFilters(requestParam);
        return bizChangeLogMapper.findPage(
                        requestParam.getCurrent(), requestParam.getSize(),
                        requestParam.getBizType(), requestParam.getBizId(),
                        requestParam.getOperationType(), requestParam.getOperatorId(),
                        requestParam.getOperatorName(), requestParam.getSuccess(),
                        requestParam.getBeginTime(), requestParam.getEndTime())
                .map(each -> BeanUtil.toBean(each, BizChangeLogVO.class));
    }

    @Override
    public BizChangeLogVO get(String id) {
        BizChangeLogDO record = bizChangeLogMapper.selectById(id);
        if (record == null) {
            throw new ClientException("变更审计日志不存在");
        }
        return BeanUtil.toBean(record, BizChangeLogVO.class);
    }

    @Override
    public byte[] export(BizChangeLogPageRequest requestParam) {
        if (!exportSlot.tryAcquire()) {
            throw new ClientException("已有审计导出正在进行，请稍后再试");
        }
        try {
            validateFilters(requestParam);
            var rows = bizChangeLogMapper.findExportRows(
                    requestParam.getBizType(), requestParam.getBizId(),
                    requestParam.getOperationType(), requestParam.getOperatorId(),
                    requestParam.getOperatorName(), requestParam.getSuccess(),
                    requestParam.getBeginTime(), requestParam.getEndTime(),
                    10001);
            if (rows.size() > 10000) {
                throw new ClientException("导出超过 10000 条，请缩小筛选范围");
            }
            var csv = new AuditCsv();
            csv.row("ID", "业务类型", "业务ID", "操作类型", "描述", "操作人", "角色", "结果", "错误摘要", "时间（UTC）");
            for (var row : rows) {
                String error = row.getErrorMessage();
                if (error != null && error.length() > 1024) {
                    error = error.substring(0, 1024) + "…";
                }
                csv.row(row.getId(), row.getBizType(), row.getBizId(), row.getOperationType(),
                        row.getActionDesc(), row.getOperatorName(), row.getOperatorRole(),
                        Boolean.TRUE.equals(row.getSuccess()) ? "成功" : "失败",
                        error, row.getCreateTime().toInstant());
            }
            return csv.bytes();
        } finally {
            exportSlot.release();
        }
    }

    private void validateFilters(BizChangeLogPageRequest requestParam) {
        if (requestParam.getBeginTime() != null && requestParam.getEndTime() != null
                && requestParam.getBeginTime().after(requestParam.getEndTime())) {
            throw new ClientException("开始时间不能晚于结束时间");
        }
        checkLength(requestParam.getBizType(), 64);
        checkLength(requestParam.getBizId(), 64);
        checkLength(requestParam.getOperationType(), 32);
        checkLength(requestParam.getOperatorId(), 64);
        checkLength(requestParam.getOperatorName(), 128);
    }

    private void checkLength(String value, int max) {
        if (value != null && value.length() > max) {
            throw new ClientException("审计筛选条件过长");
        }
    }
}
