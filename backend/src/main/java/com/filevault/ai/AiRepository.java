package com.filevault.ai;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiRepository {
    private final JdbcClient db;

    AiRepository(JdbcClient db) { this.db = db; }

    record IndexJob(String id, long owner, String fileId, String version, String state,
                    int attempts, String error, Integer chunks, String indexVersion) { }
    record Ref(String fileId, String version) { }
    record Conversation(String id, String scope, String createdAt, String title) { }

    private static final String COLUMNS = """
            id, owner_id AS owner, file_id AS fileId, version, state,
            attempts, error_code AS error, chunk_count AS chunks, index_version AS indexVersion
            """;
    private static final String OWNS_SCHEMA_LOCK = " AND IS_USED_LOCK(" + AiDeployment.LOCK_NAME_SQL
            + ")=CONNECTION_ID() ";

    void enqueue(String id, long owner, Ref ref, boolean rebuild) {
        db.sql("""
                INSERT INTO ai_index_jobs(id, owner_id, file_id, version, ready_at) VALUES(?,?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE
                    attempts=IF(state='FAILED' OR (? AND state='SUCCEEDED'),0,attempts),
                    ready_at=IF(state='FAILED' OR (? AND state='SUCCEEDED'),UTC_TIMESTAMP(6),ready_at),
                    error_code=IF(state='FAILED' OR (? AND state='SUCCEEDED'),NULL,error_code),
                    chunk_count=IF((? AND state='SUCCEEDED'),NULL,chunk_count),
                    index_version=IF((? AND state='SUCCEEDED'),NULL,index_version),
                    state=IF(state='FAILED' OR (? AND state='SUCCEEDED'),'PENDING',state)
                """).params(id, owner, ref.fileId(), ref.version(), rebuild, rebuild, rebuild,
                        rebuild, rebuild, rebuild).update();
    }

    IndexJob ownJob(long owner, String id) {
        return db.sql("SELECT " + COLUMNS + " FROM ai_index_jobs WHERE owner_id=? AND id=?")
                .params(owner, id).query(IndexJob.class).optional().orElse(null);
    }

    IndexJob version(long owner, Ref ref) {
        return db.sql("SELECT " + COLUMNS + " FROM ai_index_jobs WHERE owner_id=? AND file_id=? AND version=?")
                .params(owner, ref.fileId(), ref.version()).query(IndexJob.class).optional().orElse(null);
    }

    List<Ref> indexed(long owner) {
        return db.sql("""
                SELECT j.file_id AS fileId, j.version
                FROM ai_index_jobs j JOIN user_files f ON f.owner_id=j.owner_id AND f.id=j.file_id
                JOIN file_objects o ON o.owner_id=f.owner_id AND o.id=f.object_id AND o.sha256=j.version
                WHERE j.owner_id=? AND j.state='SUCCEEDED' AND f.deleted_at IS NULL
                ORDER BY f.created_at DESC,f.id DESC LIMIT 30
                """).param(owner).query(Ref.class).list();
    }

    List<IndexJob> due() {
        return db.sql("SELECT " + COLUMNS + """
                FROM ai_index_jobs
                WHERE ((state='PENDING' AND ready_at<=UTC_TIMESTAMP(6))
                  OR (state='RUNNING' AND lease_until<=UTC_TIMESTAMP(6)))
                """ + OWNS_SCHEMA_LOCK + "ORDER BY ready_at,id LIMIT 3").query(IndexJob.class).list();
    }

    List<IndexJob> deleted() {
        return db.sql("SELECT " + COLUMNS + """
                FROM ai_index_jobs WHERE state<>'CANCELLED' AND ready_at<=UTC_TIMESTAMP(6)
                AND EXISTS (SELECT 1 FROM user_files f WHERE f.id=ai_index_jobs.file_id
                    AND f.owner_id=ai_index_jobs.owner_id AND f.deleted_at IS NOT NULL)
                """ + OWNS_SCHEMA_LOCK + "ORDER BY id LIMIT 3").query(IndexJob.class).list();
    }

    boolean claim(String id, String token) {
        return db.sql("""
                UPDATE ai_index_jobs SET state='RUNNING', attempts=attempts+1, claim_token=?,
                    lease_until=TIMESTAMPADD(SECOND,180,UTC_TIMESTAMP(6))
                WHERE id=? AND attempts<3 AND ((state='PENDING' AND ready_at<=UTC_TIMESTAMP(6))
                    OR (state='RUNNING' AND lease_until<=UTC_TIMESTAMP(6)))
                """ + OWNS_SCHEMA_LOCK).params(token,id).update() == 1;
    }

    void exhaust(String id) {
        db.sql("""
                UPDATE ai_index_jobs SET state='FAILED', error_code='AI_LEASE_EXPIRED', claim_token=NULL, lease_until=NULL
                WHERE id=? AND state='RUNNING' AND attempts>=3 AND lease_until<=UTC_TIMESTAMP(6)
                """ + OWNS_SCHEMA_LOCK).param(id).update();
    }

    void done(String id, String token, String state, String error, int count, String version) {
        db.sql("""
                UPDATE ai_index_jobs SET state=?, error_code=?, chunk_count=?, index_version=?, claim_token=NULL, lease_until=NULL,
                    ready_at=TIMESTAMPADD(SECOND,15 * attempts,UTC_TIMESTAMP(6))
                WHERE id=? AND state='RUNNING' AND claim_token=?
                """ + OWNS_SCHEMA_LOCK).params(state,error,count,version,id,token).update();
    }

    void cancelDeleted(String id, boolean retry) {
        db.sql("""
                UPDATE ai_index_jobs SET state=IF(?,state,'CANCELLED'), claim_token=NULL, lease_until=NULL,
                    ready_at=TIMESTAMPADD(SECOND,60,UTC_TIMESTAMP(6))
                WHERE id=? AND EXISTS (SELECT 1 FROM user_files f WHERE f.id=ai_index_jobs.file_id
                    AND f.owner_id=ai_index_jobs.owner_id AND f.deleted_at IS NOT NULL)
                """ + OWNS_SCHEMA_LOCK).params(retry,id).update();
    }

    void createConversation(String id, long owner, String scope, String title) {
        db.sql("INSERT INTO ai_conversations(id,owner_id,scope,title) VALUES (?,?,?,?)")
                .params(id,owner,scope,title).update();
    }

    Conversation conversation(long owner, String id) {
        return db.sql("""
                SELECT id, scope, CAST(created_at AS CHAR) AS createdAt, title FROM ai_conversations
                WHERE owner_id=? AND id=? AND deleted_at IS NULL
                """).params(owner,id).query(Conversation.class).optional().orElse(null);
    }

    List<Conversation> conversations(long owner, int page) {
        return db.sql("""
                SELECT id, '[]' AS scope, CAST(created_at AS CHAR) AS createdAt, title FROM ai_conversations
                WHERE owner_id=? AND deleted_at IS NULL ORDER BY created_at DESC,id DESC LIMIT 30 OFFSET ?
                """).params(owner,page * 30L).query(Conversation.class).list();
    }

    void deleteConversation(long owner, String id) {
        db.sql("UPDATE ai_conversations SET deleted_at=UTC_TIMESTAMP(6) WHERE owner_id=? AND id=?")
                .params(owner,id).update();
    }
}
