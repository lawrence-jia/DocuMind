package com.documind.kb.dao.mapper;

import com.documind.kb.multimodal.ImageTask;

import org.apache.ibatis.annotations.*;

import java.util.*;

@Mapper
public interface DocumentImageTaskMapper {
    void insert(@Param("t") ImageTask task);

    List<ImageTask> due();

    int dispatched(@Param("id") String id);

    ImageTask find(@Param("id") String id);

    ImageTask lock(@Param("id") String id);

    int claim(@Param("id") String id, @Param("token") String token, @Param("seconds") int seconds);

    int finish(
            @Param("t") ImageTask task,
            @Param("state") String state,
            @Param("error") String error,
            @Param("result") String result);

    int retry(@Param("t") ImageTask task, @Param("error") String error);

    int unfinished(@Param("doc") String doc, @Param("version") long version);

    int failures(@Param("doc") String doc, @Param("version") long version);

    int cancelOtherAttempts(@Param("doc") String doc, @Param("version") long version);

    void cancelDocument(@Param("doc") String doc);

    List<ImageTask> forDocument(@Param("doc") String doc);
}
