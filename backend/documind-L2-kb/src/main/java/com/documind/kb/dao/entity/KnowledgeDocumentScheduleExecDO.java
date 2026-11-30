package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 知识库文档定时刷新执行记录实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@TableName("t_knowledge_document_schedule_exec")
public class KnowledgeDocumentScheduleExecDO {

    @TableId(type = IdType.ASSIGN_ID)
    private String id;

    /**
     * 定时任务 ID
     */
    private String scheduleId;

    /**
     * 文档 ID
     */
    private String docId;

    /**
     * 知识库 ID
     */
    private String kbId;

    /**
     * 执行状态
     */
    private String status;

    /**
     * 执行信息
     */
    private String message;
    /** 执行时取得的租约令牌，迟到线程不能使用其他轮次的租约发布。 */
    private String lockToken;
    /** 从下载前开始计时；用于恢复尚未创建分块任务的卡死执行。 */
    private Date deadline;
    /** 本次开始时推算的下次执行时间，最终摘要按结束时的有效 Cron 推进。 */
    private Date nextRunTime;
    /** 发布前保留旧文件；只有发布事务提交后才安排回收。 */
    private String oldFileUrl;
    /** 上传前登记的确定对象键，上传异常或进程退出后仍可定位并清理。 */
    private String candidateUrl;

    /**
     * 开始时间
     */
    private Date startTime;

    /**
     * 结束时间
     */
    private Date endTime;

    /**
     * 文件名
     */
    private String fileName;

    /**
     * 文件大小
     */
    private Long fileSize;

    /**
     * 内容哈希
     */
    private String contentHash;

    /**
     * ETag
     */
    private String etag;

    /**
     * Last-Modified
     */
    private String lastModified;

    @TableField(fill = FieldFill.INSERT)
    private Date createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Date updateTime;
}
