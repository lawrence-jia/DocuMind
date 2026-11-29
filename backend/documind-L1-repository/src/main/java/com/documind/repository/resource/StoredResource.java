package com.documind.repository.resource;

import com.fasterxml.jackson.annotation.JsonIgnore;

import lombok.Data;

import java.util.Date;

@Data
public class StoredResource {
    private String handle;
    @JsonIgnore private String scopeId;
    @JsonIgnore private String provider;
    @JsonIgnore private String bucket;
    @JsonIgnore private String objectKey;
    private String mimeType;
    private String originalName;
    private Long size;
    private String contentHash;
    @JsonIgnore private String dedupKey;
    private String state;
    @JsonIgnore private Date orphanAfter;
    private Date createTime;
    private Date updateTime;

    public String reference() {
        return "resource://" + handle;
    }

    @JsonIgnore
    public String physicalPath() {
        return provider + "://" + bucket + "/" + objectKey;
    }
}
