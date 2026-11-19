package com.filevault.ai;

import com.filevault.common.ApiException;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
class AiStreamJournal {
    record Key(long owner, String thread, String run) { }
    record Run(String requestId, String status, int sequence, boolean timedOut, boolean expired) {
        boolean active() { return status.equals("ACTIVE"); }
    }
    record Frame(int sequence, String type, String data) { }

    private static final String RUN = """
            SELECT request_id AS requestId, status, last_sequence AS sequence,
                   created_at <= TIMESTAMPADD(SECOND,-100,UTC_TIMESTAMP(6)) AS timedOut,
                   status <> 'ACTIVE' AND updated_at <= TIMESTAMPADD(DAY,-1,UTC_TIMESTAMP(6)) AS expired
            FROM ai_stream_runs WHERE owner_id=? AND conversation_id=? AND run_id=?
            """;
    private final JdbcClient db;
    private final TransactionTemplate tx;

    AiStreamJournal(JdbcClient db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    boolean create(Key key, String requestId) {
        return Boolean.TRUE.equals(tx.execute(state -> {
            // Serialize admission on the conversation without holding a lock across Python I/O.
            db.sql("SELECT id FROM ai_conversations WHERE owner_id=? AND id=? AND deleted_at IS NULL FOR UPDATE")
                    .params(key.owner(),key.thread()).query(String.class).optional().orElseThrow(AiAccess::missing);
            var existing = read(key, false);
            if (existing != null) {
                if (!existing.requestId().equals(requestId)) {
                    throw new ApiException(HttpStatus.CONFLICT,"RUN_ID_CONFLICT","This run belongs to another request.");
                }
                return false;
            }
            long active = db.sql("""
                    SELECT COUNT(*) FROM ai_stream_runs WHERE owner_id=? AND conversation_id=? AND status='ACTIVE'
                    AND created_at > TIMESTAMPADD(SECOND,-100,UTC_TIMESTAMP(6))
                    """).params(key.owner(),key.thread()).query(Long.class).single();
            if (active > 0) throw new ApiException(HttpStatus.CONFLICT,"TURN_IN_PROGRESS","A turn is already active.");
            db.sql("INSERT INTO ai_stream_runs(owner_id,conversation_id,run_id,request_id) VALUES(?,?,?,?)")
                    .params(key.owner(),key.thread(),key.run(),requestId).update();
            return true;
        }));
    }

    Run get(Key key) {
        var row = read(key, false);
        if (row == null) throw new ApiException(HttpStatus.NOT_FOUND,"STREAM_NOT_FOUND","Stream is unavailable.");
        if (row.active() && row.timedOut()) {
            finish(key,"FAILED","RUN_INTERRUPTED");
            row = read(key, false);
        }
        if (row.expired()) throw new ApiException(HttpStatus.GONE,"STREAM_EXPIRED","Stream replay has expired.");
        return row;
    }

    private Run read(Key key, boolean lock) {
        return db.sql(RUN + (lock ? " FOR UPDATE" : "")).params(key.owner(),key.thread(),key.run())
                .query(Run.class).optional().orElse(null);
    }

    List<Frame> after(Key key, int sequence) {
        return db.sql("""
                SELECT event_sequence AS sequence, event_type AS type, CAST(event_data AS CHAR) AS data
                FROM ai_stream_events WHERE owner_id=? AND conversation_id=? AND run_id=?
                AND event_sequence>? ORDER BY event_sequence LIMIT 128
                """).params(key.owner(),key.thread(),key.run(),sequence).query(Frame.class).list();
    }

    void append(Key key, int sequence, String type, String data) {
        tx.executeWithoutResult(state -> {
            var run = read(key, true);
            if (run == null || !run.active() || sequence <= run.sequence()) return;
            if (sequence != run.sequence() + 1) {
                throw new ApiException(HttpStatus.BAD_GATEWAY,"INVALID_STREAM_FRAME","Stream sequence has a gap.");
            }
            insert(key, sequence, type, data);
            int lastSequence = sequence;
            String status = "ACTIVE";
            if (type.equals("answer")) {
                lastSequence = sequence + 1;
                insert(key, lastSequence, "complete", "{}");
                status = "COMPLETED";
            } else if (type.equals("error")) {
                status = "FAILED";
            }
            update(key, lastSequence, status);
        });
    }

    boolean finish(Key key, String status, String code) {
        return Boolean.TRUE.equals(tx.execute(state -> {
            var run = read(key, true);
            if (run == null || !run.active()) return false;
            int sequence = run.sequence() + 1;
            insert(key, sequence, "error", "{\"code\":\"" + code + "\"}");
            update(key, sequence, status);
            return true;
        }));
    }

    private void insert(Key key, int sequence, String type, String data) {
        db.sql("""
                INSERT INTO ai_stream_events(owner_id,conversation_id,run_id,event_sequence,event_type,event_data)
                VALUES(?,?,?,?,?,?)
                """).params(key.owner(),key.thread(),key.run(),sequence,type,data).update();
    }

    private void update(Key key, int sequence, String status) {
        db.sql("""
                UPDATE ai_stream_runs SET last_sequence=?,status=?,updated_at=UTC_TIMESTAMP(6)
                WHERE owner_id=? AND conversation_id=? AND run_id=?
                """).params(sequence,status,key.owner(),key.thread(),key.run()).update();
    }
}
