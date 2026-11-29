package com.documind.kb.dao.mapper;

import org.apache.ibatis.annotations.*;

import java.util.*;

@Mapper
public interface DocumentPostprocessMapper {
    @Insert(
            "INSERT INTO t_document_postprocess(id,doc_id,kb_id,task_id,parse_version,config)"
                + " VALUES(#{id},#{docId},#{kbId},#{taskId},#{version},CAST(#{config} AS jsonb)) ON"
                + " CONFLICT(doc_id,parse_version) DO NOTHING")
    int plan(String id, String docId, String kbId, String taskId, long version, String config);

    @Select(
            "SELECT id FROM t_document_postprocess WHERE (status='pending' AND"
                + " available_at<=CURRENT_TIMESTAMP) OR (status='running' AND"
                + " lease_until<CURRENT_TIMESTAMP) ORDER BY available_at LIMIT 5")
    List<String> due();

    @Select(
            value =
                    "UPDATE t_document_postprocess SET"
                        + " status='running',attempts=attempts+1,lease_token=#{token},lease_until=CURRENT_TIMESTAMP+make_interval(secs=>#{leaseSeconds}),update_time=CURRENT_TIMESTAMP"
                        + " WHERE id=#{id} AND ((status='pending' AND"
                        + " available_at<=CURRENT_TIMESTAMP) OR (status='running' AND"
                        + " lease_until<CURRENT_TIMESTAMP)) RETURNING"
                        + " id,doc_id,kb_id,task_id,parse_version,config::text,attempts",
            affectData = true)
    Map<String, Object> claim(String id, String token, int leaseSeconds);

    @Update(
            "UPDATE t_document_postprocess SET"
                + " lease_until=CURRENT_TIMESTAMP+make_interval(secs=>#{leaseSeconds}),update_time=CURRENT_TIMESTAMP"
                + " WHERE id=#{id} AND lease_token=#{token} AND status='running' AND"
                + " lease_until>CURRENT_TIMESTAMP")
    int renew(String id, String token, int leaseSeconds);

    @Select(
            "SELECT COUNT(*) FROM t_document_postprocess WHERE id=#{id} AND lease_token=#{token}"
                + " AND status='running' AND lease_until>CURRENT_TIMESTAMP")
    int owns(String id, String token);

    @Update(
            "UPDATE t_document_postprocess SET"
                + " status=#{status},lease_token=NULL,lease_until=NULL,error_message=#{error},available_at=CURRENT_TIMESTAMP+interval"
                + " '30 seconds',update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND"
                + " lease_token=#{token} AND status='running'")
    int finish(String id, String token, String status, String error);

    @Select(
            "SELECT id,status,attempts,error_message,parse_version,create_time,update_time FROM"
                + " t_document_postprocess WHERE doc_id=#{docId} ORDER BY parse_version DESC LIMIT"
                + " 10")
    List<Map<String, Object>> status(String docId);
}
