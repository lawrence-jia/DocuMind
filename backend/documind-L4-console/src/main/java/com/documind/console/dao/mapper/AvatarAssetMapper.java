package com.documind.console.dao.mapper;

import org.apache.ibatis.annotations.Param;

public interface AvatarAssetMapper {
    void insertAsset(@Param("key") String key, @Param("userId") String userId, @Param("url") String url);

    String lockOldUnreferencedAsset();

    void deleteAsset(@Param("key") String key);
}
