package com.documind.repository.storage.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 存储文件元数据 DTO
 *
 * <p>数据平面抽象层（L1 documind-repository）与上层业务域（如 L2 documind-kb）交互的文件元数据传输对象。
 * 封装底层对象存储（MinIO / S3 / 本地存储）的文件核心属性。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StoredFileDTO implements Serializable {
    private String url;

    private String detectedType;

    private String contentHash;

    private String mimeType;

    private  Long size;

    private String originalFilename;
}
