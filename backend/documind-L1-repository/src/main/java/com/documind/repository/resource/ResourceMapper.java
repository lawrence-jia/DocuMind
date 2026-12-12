package com.documind.repository.resource;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TStoredResourceRecord;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_RESOURCE_BINDING;
import static com.documind.jooq.Tables.T_STORED_RESOURCE;

@Repository
@RequiredArgsConstructor
public class ResourceMapper {

    private final DSLContext dsl;

    public int stage(StoredResource r) {
        return dsl.insertInto(T_STORED_RESOURCE)
                .set(T_STORED_RESOURCE.HANDLE, r.getHandle())
                .set(T_STORED_RESOURCE.SCOPE_ID, r.getScopeId())
                .set(T_STORED_RESOURCE.PROVIDER, r.getProvider())
                .set(T_STORED_RESOURCE.BUCKET, r.getBucket())
                .set(T_STORED_RESOURCE.OBJECT_KEY, r.getObjectKey())
                .set(T_STORED_RESOURCE.MIME_TYPE, r.getMimeType())
                .set(T_STORED_RESOURCE.ORIGINAL_NAME, r.getOriginalName())
                .set(T_STORED_RESOURCE.SIZE, r.getSize())
                .set(T_STORED_RESOURCE.CONTENT_HASH, r.getContentHash())
                .set(T_STORED_RESOURCE.DEDUP_KEY, r.getDedupKey())
                .set(T_STORED_RESOURCE.STATE, "staging")
                .set(T_STORED_RESOURCE.ORPHAN_AFTER, JooqPgSupport.toLocalDateTime(r.getOrphanAfter()))
                .onConflictDoNothing()
                .execute();
    }

    public StoredResource find(String handle) {
        return dsl.selectFrom(T_STORED_RESOURCE)
                .where(T_STORED_RESOURCE.HANDLE.eq(handle))
                .fetchOne(this::toStoredResource);
    }

    public StoredResource lock(String handle) {
        return dsl.selectFrom(T_STORED_RESOURCE)
                .where(T_STORED_RESOURCE.HANDLE.eq(handle))
                .forUpdate()
                .fetchOne(this::toStoredResource);
    }

    public StoredResource reusable(String scope, String hash) {
        return dsl.selectFrom(T_STORED_RESOURCE)
                .where(T_STORED_RESOURCE.SCOPE_ID.eq(scope))
                .and(T_STORED_RESOURCE.DEDUP_KEY.eq(hash))
                .and(T_STORED_RESOURCE.STATE.in("staging", "active"))
                .fetchOne(this::toStoredResource);
    }

    public int activate(String handle) {
        return dsl.update(T_STORED_RESOURCE)
                .set(T_STORED_RESOURCE.STATE, "active")
                .set(T_STORED_RESOURCE.UPDATE_TIME, LocalDateTime.now())
                .where(T_STORED_RESOURCE.HANDLE.eq(handle))
                .and(T_STORED_RESOURCE.STATE.in("staging", "active"))
                .execute();
    }

    public void bind(Binding b) {
        LocalDateTime expires = JooqPgSupport.toLocalDateTime(b.expiresAt());
        dsl.insertInto(T_RESOURCE_BINDING)
                .set(T_RESOURCE_BINDING.HANDLE, b.handle())
                .set(T_RESOURCE_BINDING.OWNER_TYPE, b.ownerType())
                .set(T_RESOURCE_BINDING.OWNER_ID, b.ownerId())
                .set(T_RESOURCE_BINDING.RELATION, b.relation())
                .set(T_RESOURCE_BINDING.CLAIM_KEY, b.claimKey())
                .set(T_RESOURCE_BINDING.EXPIRES_AT, expires)
                .onConflict(
                        T_RESOURCE_BINDING.HANDLE,
                        T_RESOURCE_BINDING.OWNER_TYPE,
                        T_RESOURCE_BINDING.OWNER_ID,
                        T_RESOURCE_BINDING.RELATION,
                        T_RESOURCE_BINDING.CLAIM_KEY)
                .doUpdate()
                .set(
                        T_RESOURCE_BINDING.EXPIRES_AT,
                        DSL.when(
                                        T_RESOURCE_BINDING.EXPIRES_AT.isNull()
                                                .or(DSL.excluded(T_RESOURCE_BINDING.EXPIRES_AT).isNull()),
                                        DSL.val((LocalDateTime) null, T_RESOURCE_BINDING.EXPIRES_AT.getDataType()))
                                .otherwise(DSL.greatest(
                                        T_RESOURCE_BINDING.EXPIRES_AT,
                                        DSL.excluded(T_RESOURCE_BINDING.EXPIRES_AT))))
                .execute();
    }

    public List<Binding> bindings(String handle) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.select(
                        T_RESOURCE_BINDING.HANDLE,
                        T_RESOURCE_BINDING.OWNER_TYPE,
                        T_RESOURCE_BINDING.OWNER_ID,
                        T_RESOURCE_BINDING.RELATION,
                        T_RESOURCE_BINDING.CLAIM_KEY,
                        T_RESOURCE_BINDING.EXPIRES_AT)
                .from(T_RESOURCE_BINDING)
                .where(T_RESOURCE_BINDING.HANDLE.eq(handle))
                .and(T_RESOURCE_BINDING.EXPIRES_AT.isNull().or(T_RESOURCE_BINDING.EXPIRES_AT.gt(now)))
                .fetch(r -> new Binding(
                        r.get(T_RESOURCE_BINDING.HANDLE),
                        r.get(T_RESOURCE_BINDING.OWNER_TYPE),
                        r.get(T_RESOURCE_BINDING.OWNER_ID),
                        r.get(T_RESOURCE_BINDING.RELATION),
                        r.get(T_RESOURCE_BINDING.CLAIM_KEY),
                        JooqPgSupport.toDate(r.get(T_RESOURCE_BINDING.EXPIRES_AT))));
    }

    public void release(String ownerType, String ownerId) {
        dsl.deleteFrom(T_RESOURCE_BINDING)
                .where(T_RESOURCE_BINDING.OWNER_TYPE.eq(ownerType))
                .and(T_RESOURCE_BINDING.OWNER_ID.eq(ownerId))
                .execute();
    }

    public void releaseClaim(String ownerType, String ownerId, String claim) {
        dsl.deleteFrom(T_RESOURCE_BINDING)
                .where(T_RESOURCE_BINDING.OWNER_TYPE.eq(ownerType))
                .and(T_RESOURCE_BINDING.OWNER_ID.eq(ownerId))
                .and(T_RESOURCE_BINDING.CLAIM_KEY.eq(claim))
                .execute();
    }

    public List<String> cleanupCandidates() {
        LocalDateTime now = LocalDateTime.now();
        return dsl.select(T_STORED_RESOURCE.HANDLE)
                .from(T_STORED_RESOURCE)
                .where(T_STORED_RESOURCE.STATE.in("staging", "active", "deleting"))
                .and(T_STORED_RESOURCE.ORPHAN_AFTER.lt(now))
                .andNotExists(
                        dsl.selectOne()
                                .from(T_RESOURCE_BINDING)
                                .where(T_RESOURCE_BINDING.HANDLE.eq(T_STORED_RESOURCE.HANDLE))
                                .and(T_RESOURCE_BINDING.EXPIRES_AT.isNull().or(T_RESOURCE_BINDING.EXPIRES_AT.gt(now))))
                .orderBy(T_STORED_RESOURCE.ORPHAN_AFTER)
                .limit(100)
                .fetch(T_STORED_RESOURCE.HANDLE);
    }

    public int activeClaims(String handle) {
        LocalDateTime now = LocalDateTime.now();
        Integer count = dsl.selectCount()
                .from(T_RESOURCE_BINDING)
                .where(T_RESOURCE_BINDING.HANDLE.eq(handle))
                .and(T_RESOURCE_BINDING.EXPIRES_AT.isNull().or(T_RESOURCE_BINDING.EXPIRES_AT.gt(now)))
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public void deleting(String handle) {
        dsl.update(T_STORED_RESOURCE)
                .set(T_STORED_RESOURCE.STATE, "deleting")
                .set(T_STORED_RESOURCE.UPDATE_TIME, LocalDateTime.now())
                .where(T_STORED_RESOURCE.HANDLE.eq(handle))
                .execute();
    }

    public void deleted(String handle) {
        dsl.update(T_STORED_RESOURCE)
                .set(T_STORED_RESOURCE.STATE, "deleted")
                .set(T_STORED_RESOURCE.UPDATE_TIME, LocalDateTime.now())
                .where(T_STORED_RESOURCE.HANDLE.eq(handle))
                .execute();
    }

    private StoredResource toStoredResource(TStoredResourceRecord r) {
        StoredResource s = new StoredResource();
        s.setHandle(r.getHandle());
        s.setScopeId(r.getScopeId());
        s.setProvider(r.getProvider());
        s.setBucket(r.getBucket());
        s.setObjectKey(r.getObjectKey());
        s.setMimeType(r.getMimeType());
        s.setOriginalName(r.getOriginalName());
        s.setSize(r.getSize());
        s.setContentHash(r.getContentHash());
        s.setDedupKey(r.getDedupKey());
        s.setState(r.getState());
        s.setOrphanAfter(JooqPgSupport.toDate(r.getOrphanAfter()));
        s.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        s.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        return s;
    }

    public record Binding(
            String handle,
            String ownerType,
            String ownerId,
            String relation,
            String claimKey,
            Date expiresAt) {}
}
