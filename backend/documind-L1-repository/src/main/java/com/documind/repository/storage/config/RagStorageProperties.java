package com.documind.repository.storage.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Data
@Component
@ConfigurationProperties(prefix = "rag.storage")
public class RagStorageProperties {
    /**
     * 存储后端类型
     * 可选 s3（rustfs / minio，默认）/ oss（阿里云）
     */
    private String type = "s3";

    /**
     * 全局知识库桶：所有知识库文档共用，按 collectionName 目录隔离
     * <p>
     * 私有桶，文档仅服务端 openStream 读取，不对外直连；OSS 桶名全局唯一，生产需按部署覆盖
     */
    private String kbBucket = "documind-sources";

    /**
     * 多模态资产桶：PDF 抽出的图片等，公共读，供浏览器匿名直连预览
     */
    private String assetBucket = "documind-assets";

    /** Private resource objects; access only through authorized resource handles. */
    private String resourceBucket = "documind-resources";

    /**
     * S3 兼容存储配置（type=s3 生效）
     */
    private S3 s3 = new S3();

    /**
     * 阿里云 OSS 配置（type=oss 生效）
     */
    private Oss oss = new Oss();

    @Data
    public static class S3 {

        /**
         * S3 服务端点，如 rustfs 的 <a href="http://localhost:9000">...</a>
         */
        private String endpoint;

        /**
         * 访问密钥 ID
         */
        private String accessKey;

        /**
         * 访问密钥
         */
        private String secretKey;

        /**
         * 区域，S3 兼容存储通常任填，默认 us-east-1
         */
        private String region = "us-east-1";

        /**
         * 是否强制 path-style 寻址：rustfs / minio 需为 true
         */
        private boolean pathStyle = true;

        /**
         * 浏览器可直连的公开基址，内外网端点不同时配置；留空回退 endpoint
         */
        private String publicUrl;

        /**
         * 公开基址：留空时回退 endpoint
         */
        public String resolvePublicUrl() {
            return StringUtils.hasText(publicUrl) ? publicUrl : endpoint;
        }
    }

    @Data
    public static class Oss {

        /**
         * OSS 服务端点，如 <a href="https://oss-cn-hangzhou.aliyuncs.com">...</a>
         */
        private String endpoint;

        /**
         * 访问密钥 ID
         */
        private String accessKey;

        /**
         * 访问密钥
         */
        private String secretKey;

        /**
         * 区域，如 cn-hangzhou，OSS V4 签名可能需要
         */
        private String region;

        /**
         * 资产公开访问基址（虚拟主机式，已含 bucket 子域），如 <a href="https://ragent-assets.oss-cn-hangzhou.aliyuncs.com">...</a>
         */
        private String publicUrl;
    }
}
