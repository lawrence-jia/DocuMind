package com.documind.kb.service.impl;

import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.schedule.CronScheduleHelper;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.enums.SourceType;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private KnowledgeScheduleProperties knowledgeScheduleProperties;
    private FileStorageService fileStorageService;
    private RemoteFileFetcher remoteFileFetcher;

    @Override
    public KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam, MultipartFile file) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        Assert.notNull(kbDO, () -> new ClientException("知识库不存在"));

        SourceType sourceType = SourceType.valueOf(requestParam.getSourceType());
        validateSourceAndSchedule(sourceType, requestParam);

        StoredFileDTO stored = resolveStoredFile(kbDO.getCollectionName(), sourceType, requestParam.getSourceLocation(), file);

        return null;
    }

    private StoredFileDTO resolveStoredFile(String bucketName, SourceType sourceType, String sourceLocation, MultipartFile file) {
        // 分支 1：本地文件上传
        if (SourceType.FILE == sourceType) {
            Assert.notNull(file, () -> new ClientException("上传文件不能为空"));
            return fileStorageService.upload(bucketName, file);
        }
        // 分支 2：远程 URL 抓取
        return remoteFileFetcher.fetchAndStore(bucketName, sourceLocation);
    }


    /**
     * 来源地址校验：当数据来源类型为 URL（网页接入）时，校验来源地址 sourceLocation 不能为空。
     * 定时调度校验（仅在来源为 URL 且开启了定时同步时生效）：
     * 校验 Cron 表达式 scheduleCron 不能为空；
     * 校验 Cron 表达式格式是否合法；
     * 校验调度执行周期是否满足系统的最小时间间隔要求（避免任务调度过于频繁）。
     * @param sourceType
     * @param requestParam
     */
    private void validateSourceAndSchedule(SourceType sourceType, KnowledgeDocumentUploadDTO requestParam) {
        String sourceLocation = StrUtil.trimToNull(requestParam.getSourceLocation());
        // 判断来源是否为空
        if (SourceType.URL == sourceType && !StringUtils.hasText(sourceLocation)) {
            throw new ClientException("来源地址不能为空");
        }
        // 判断是否定时来取
        if (!isScheduleEnabled(sourceType, requestParam)) {
            return;
        }
        String scheduleCron = StrUtil.trimToNull(requestParam.getScheduleCron());
        if (!StringUtils.hasText(scheduleCron)) {
            throw new ClientException("定时表达式不能为空");
        }
        try {
            if (CronScheduleHelper.isIntervalLessThan(scheduleCron, new java.util.Date(), knowledgeScheduleProperties.getMinIntervalSeconds())) {
                throw new ClientException("定时周期不能小于 " + knowledgeScheduleProperties.getMinIntervalSeconds() + " 秒");
            }
        } catch (IllegalArgumentException e) {
            throw new ClientException("定时表达式不合法");
        }
    }

    private boolean isScheduleEnabled(SourceType sourceType, KnowledgeDocumentUploadDTO requestParam) {
        return SourceType.URL == sourceType && Boolean.TRUE.equals(requestParam.getScheduleEnabled());
    }
}
