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

package com.documind.console.audit.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.console.audit.controller.request.BizChangeLogPageRequest;
import com.documind.console.audit.controller.vo.BizChangeLogVO;
import com.documind.repository.audit.dao.entity.BizChangeLogDO;
import com.documind.repository.audit.dao.mapper.BizChangeLogMapper;
import com.documind.console.audit.service.BizChangeLogService;
import com.documind.foundation.exceptions.ClientException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class BizChangeLogServiceImpl implements BizChangeLogService {

    private final BizChangeLogMapper bizChangeLogMapper;

    @Override
    public IPage<BizChangeLogVO> page(BizChangeLogPageRequest requestParam) {
        if (requestParam.getCurrent() < 1 || requestParam.getSize() < 1 || requestParam.getSize() > 100 || (requestParam.getCurrent() - 1) > Integer.MAX_VALUE / requestParam.getSize()) throw new ClientException("分页参数无效");
        Page<BizChangeLogDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        var queryWrapper = query(requestParam);
        return bizChangeLogMapper.selectPage(page, queryWrapper)
                .convert(each -> BeanUtil.toBean(each, BizChangeLogVO.class));
    }

    @Override
    public BizChangeLogVO get(String id) {
        BizChangeLogDO record = bizChangeLogMapper.selectById(id);
        if (record == null) {
            throw new ClientException("变更审计日志不存在");
        }
        return BeanUtil.toBean(record, BizChangeLogVO.class);
    }
    private final java.util.concurrent.Semaphore exportSlot=new java.util.concurrent.Semaphore(1);

    @Override
    public byte[] export(BizChangeLogPageRequest requestParam) {
        if(!exportSlot.tryAcquire()) throw new ClientException("已有审计导出正在进行，请稍后再试");
        try {
            var query=query(requestParam).select(BizChangeLogDO::getId,BizChangeLogDO::getBizType,BizChangeLogDO::getBizId,
                BizChangeLogDO::getOperationType,BizChangeLogDO::getActionDesc,BizChangeLogDO::getOperatorName,
                BizChangeLogDO::getOperatorRole,BizChangeLogDO::getSuccess,BizChangeLogDO::getErrorMessage,BizChangeLogDO::getCreateTime).last("LIMIT 10001");
            var rows=bizChangeLogMapper.selectList(query);
            if(rows.size()>10000) throw new ClientException("导出超过 10000 条，请缩小筛选范围");
            var csv=new com.documind.console.audit.service.AuditCsv();
            csv.row("ID","业务类型","业务ID","操作类型","描述","操作人","角色","结果","错误摘要","时间（UTC）");
            for(var row:rows) {
                String error=row.getErrorMessage();if(error!=null&&error.length()>1024) error=error.substring(0,1024)+"…";
                csv.row(row.getId(),row.getBizType(),row.getBizId(),row.getOperationType(),row.getActionDesc(),row.getOperatorName(),
                    row.getOperatorRole(),row.getSuccess()?"成功":"失败",error,row.getCreateTime().toInstant());
            }
            return csv.bytes();
        } finally {exportSlot.release();}
    }

    private LambdaQueryWrapper<BizChangeLogDO> query(BizChangeLogPageRequest requestParam) {
        if(requestParam.getBeginTime()!=null && requestParam.getEndTime()!=null && requestParam.getBeginTime().after(requestParam.getEndTime())) throw new ClientException("开始时间不能晚于结束时间");
        checkLength(requestParam.getBizType(),64);checkLength(requestParam.getBizId(),64);checkLength(requestParam.getOperationType(),32);
        checkLength(requestParam.getOperatorId(),64);checkLength(requestParam.getOperatorName(),128);
        return Wrappers.lambdaQuery(BizChangeLogDO.class)
                .eq(StringUtils.hasText(requestParam.getBizType()), BizChangeLogDO::getBizType, requestParam.getBizType())
                .like(StringUtils.hasText(requestParam.getBizId()), BizChangeLogDO::getBizId, requestParam.getBizId())
                .eq(StringUtils.hasText(requestParam.getOperationType()), BizChangeLogDO::getOperationType, requestParam.getOperationType())
                .eq(StringUtils.hasText(requestParam.getOperatorId()), BizChangeLogDO::getOperatorId, requestParam.getOperatorId())
                .like(StringUtils.hasText(requestParam.getOperatorName()), BizChangeLogDO::getOperatorName, requestParam.getOperatorName())
                .eq(requestParam.getSuccess() != null, BizChangeLogDO::getSuccess, requestParam.getSuccess())
                .ge(requestParam.getBeginTime() != null, BizChangeLogDO::getCreateTime, requestParam.getBeginTime())
                .le(requestParam.getEndTime() != null, BizChangeLogDO::getCreateTime, requestParam.getEndTime())
                .orderByDesc(BizChangeLogDO::getCreateTime).orderByDesc(BizChangeLogDO::getId);
    }
    private void checkLength(String value,int max) {if(value!=null && value.length()>max) throw new ClientException("审计筛选条件过长");}

}
