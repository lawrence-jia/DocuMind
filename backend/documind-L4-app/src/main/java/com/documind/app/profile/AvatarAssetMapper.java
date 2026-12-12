package com.documind.app.profile;

import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;

import static com.documind.jooq.Tables.T_USER;
import static com.documind.jooq.Tables.T_USER_AVATAR_ASSET;

@Repository
@RequiredArgsConstructor
public class AvatarAssetMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public void insertAsset(String key, String userId, String url) {
        dsl.insertInto(T_USER_AVATAR_ASSET)
                .set(T_USER_AVATAR_ASSET.OBJECT_KEY, key)
                .set(T_USER_AVATAR_ASSET.USER_ID, userId)
                .set(T_USER_AVATAR_ASSET.PUBLIC_URL, url)
                .execute();
    }

    public String lockOldUnreferencedAsset() {
        var a = T_USER_AVATAR_ASSET.as("a");
        var u = T_USER.as("u");
        return dsl.select(a.OBJECT_KEY)
                .from(a)
                .where(a.CREATE_TIME.lt(OffsetDateTime.now().minusHours(24)))
                .andNotExists(
                        dsl.selectOne()
                                .from(u)
                                .where(u.DELETED.eq(NOT_DELETED))
                                .and(u.AVATAR_KEY.eq(a.OBJECT_KEY).or(u.AVATAR.eq(a.PUBLIC_URL))))
                .orderBy(a.CREATE_TIME)
                .limit(1)
                .forUpdate()
                .of(a)
                .skipLocked()
                .fetchOne(a.OBJECT_KEY);
    }

    public void deleteAsset(String key) {
        dsl.deleteFrom(T_USER_AVATAR_ASSET)
                .where(T_USER_AVATAR_ASSET.OBJECT_KEY.eq(key))
                .execute();
    }
}
