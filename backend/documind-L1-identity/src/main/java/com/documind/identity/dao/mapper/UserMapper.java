package com.documind.identity.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.identity.dao.entity.UserDO;
import com.documind.jooq.tables.records.TUserRecord;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_USER;

/**
 * 用户数据访问层（jOOQ 实现），对应 {@code t_user} 表。
 */
@Repository
@RequiredArgsConstructor
public class UserMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private final DSLContext dsl;

    public UserDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_USER)
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public UserDO findByUsername(String username) {
        if (username == null) {
            return null;
        }
        return dsl.selectFrom(T_USER)
                .where(T_USER.USERNAME.eq(username))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public UserDO lockById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_USER)
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public long countAllAccounts() {
        Long count = dsl.selectCount().from(T_USER).fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public void lockBootstrap() {
        dsl.query("SELECT 1 FROM pg_advisory_xact_lock(4091274)").execute();
    }

    public int upgradePassword(String id, String previous, String encoded) {
        return dsl.update(T_USER)
                .set(T_USER.PASSWORD, encoded)
                .set(T_USER.UPDATE_TIME, LocalDateTime.now())
                .where(T_USER.ID.eq(id))
                .and(T_USER.PASSWORD.eq(previous))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    // 包括软删记录：与当前数据库 username 全局唯一约束保持一致。
    public long countReservedUsername(String username, String excludingId) {
        Condition cond = T_USER.USERNAME.eq(username);
        if (excludingId != null) {
            cond = cond.and(T_USER.ID.ne(excludingId));
        }
        Long count = dsl.selectCount().from(T_USER).where(cond).fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public PageResult<UserDO> findPage(long current, long size, String keyword) {
        Condition cond = T_USER.DELETED.eq(NOT_DELETED);
        if (keyword != null) {
            cond = cond.and(
                    T_USER.USERNAME.contains(keyword).or(T_USER.ROLE.contains(keyword))
            );
        }
        Long total = dsl.selectCount().from(T_USER).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<UserDO> records = dsl.selectFrom(T_USER)
                .where(cond)
                .orderBy(T_USER.UPDATE_TIME.desc(), T_USER.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public int insert(UserDO user) {
        if (user.getId() == null) {
            user.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (user.getCreateTime() == null) {
            user.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (user.getUpdateTime() == null) {
            user.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (user.getDeleted() == null) {
            user.setDeleted(0);
        }
        return dsl.insertInto(T_USER)
                .set(T_USER.ID, user.getId())
                .set(T_USER.USERNAME, user.getUsername())
                .set(T_USER.PASSWORD, user.getPassword())
                .set(T_USER.AVATAR, user.getAvatar())
                .set(T_USER.AVATAR_KEY, user.getAvatarKey())
                .set(T_USER.PREFERENCES,
                        JooqPgSupport.insertValueOrDefault(T_USER.PREFERENCES, JooqPgSupport.jsonb(user.getPreferences())))
                .set(T_USER.ROLE, user.getRole())
                .set(T_USER.CREATE_TIME, JooqPgSupport.toLocalDateTime(user.getCreateTime()))
                .set(T_USER.UPDATE_TIME, JooqPgSupport.toLocalDateTime(user.getUpdateTime()))
                .set(T_USER.DELETED, user.getDeleted().shortValue())
                .execute();
    }

    public int updatePreferences(String id, String preferencesJson) {
        return dsl.update(T_USER)
                .set(T_USER.PREFERENCES, JooqPgSupport.jsonb(preferencesJson))
                .set(T_USER.UPDATE_TIME, LocalDateTime.now())
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateAvatar(String id, String avatar, String avatarKey) {
        return dsl.update(T_USER)
                .set(T_USER.AVATAR, avatar)
                .set(T_USER.AVATAR_KEY, avatarKey)
                .set(T_USER.UPDATE_TIME, LocalDateTime.now())
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updatePassword(String id, String encodedPassword) {
        return dsl.update(T_USER)
                .set(T_USER.PASSWORD, encodedPassword)
                .set(T_USER.UPDATE_TIME, LocalDateTime.now())
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateProfile(String id, String username, String avatar, boolean clearAvatarKey) {
        var step = dsl.update(T_USER)
                .set(T_USER.USERNAME, username)
                .set(T_USER.AVATAR, avatar)
                .set(T_USER.UPDATE_TIME, LocalDateTime.now());
        if (clearAvatarKey) {
            step = step.set(T_USER.AVATAR_KEY, (String) null);
        }
        return step.where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateAdminFields(String id, String username, String role, String encodedPassword,
                                 boolean updateAvatar, String avatar, boolean clearAvatarKey) {
        var step = dsl.update(T_USER).set(T_USER.UPDATE_TIME, LocalDateTime.now());
        if (username != null) {
            step = step.set(T_USER.USERNAME, username);
        }
        if (role != null) {
            step = step.set(T_USER.ROLE, role);
        }
        if (encodedPassword != null) {
            step = step.set(T_USER.PASSWORD, encodedPassword);
        }
        if (updateAvatar) {
            step = step.set(T_USER.AVATAR, avatar);
            if (clearAvatarKey) {
                step = step.set(T_USER.AVATAR_KEY, (String) null);
            }
        }
        return step.where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int softDeleteById(String id) {
        return dsl.update(T_USER)
                .set(T_USER.DELETED, DELETED)
                .set(T_USER.UPDATE_TIME, LocalDateTime.now())
                .where(T_USER.ID.eq(id))
                .and(T_USER.DELETED.eq(NOT_DELETED))
                .execute();
    }

    private UserDO toDO(TUserRecord r) {
        return UserDO.builder()
                .id(r.getId())
                .username(r.getUsername())
                .password(r.getPassword())
                .avatar(r.getAvatar())
                .avatarKey(r.getAvatarKey())
                .preferences(JooqPgSupport.jsonbString(r.getPreferences()))
                .role(r.getRole())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .deleted(r.getDeleted() == null ? null : r.getDeleted().intValue())
                .build();
    }
}
