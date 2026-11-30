package com.documind.repository.resource;

import org.apache.ibatis.annotations.*;

import java.util.*;

@Mapper
public interface ResourceMapper {
    int stage(@Param("r") StoredResource resource);

    StoredResource find(@Param("handle") String handle);

    StoredResource lock(@Param("handle") String handle);

    StoredResource reusable(@Param("scope") String scope, @Param("hash") String hash);

    int activate(@Param("handle") String handle);

    void bind(@Param("b") Binding binding);

    List<Binding> bindings(@Param("handle") String handle);

    void release(@Param("type") String ownerType, @Param("id") String ownerId);

    void releaseClaim(
            @Param("type") String ownerType,
            @Param("id") String ownerId,
            @Param("claim") String claim);

    List<String> cleanupCandidates();

    int activeClaims(@Param("handle") String handle);

    void deleting(@Param("handle") String handle);

    void deleted(@Param("handle") String handle);

    void grant(
            @Param("hash") String tokenHash,
            @Param("handle") String handle,
            @Param("user") String userId,
            @Param("expires") Date expires);

    Grant findGrant(@Param("hash") String hash);

    void revoke(@Param("hash") String hash, @Param("user") String userId);

    void cleanGrants();

    record Binding(
            String handle,
            String ownerType,
            String ownerId,
            String relation,
            String claimKey,
            Date expiresAt) {}

    record Grant(String handle, String userId, Date expiresAt) {}
}
