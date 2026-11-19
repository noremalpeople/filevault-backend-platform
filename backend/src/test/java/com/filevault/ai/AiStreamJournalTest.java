package com.filevault.ai;

import com.filevault.common.ApiException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="FILEVAULT_IT", matches="true")
class AiStreamJournalTest {
    private static JdbcClient db;
    private static TransactionTemplate tx;
    private long owner;
    private AiStreamJournal.Key key;

    @BeforeAll
    static void migrate() {
        var port = System.getenv().getOrDefault("FILEVAULT_DB_PORT","3308");
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + port + "/filevault_dev",
                System.getenv().getOrDefault("FILEVAULT_DB_USER","filevault_app"), System.getenv("FILEVAULT_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = JdbcClient.create(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @BeforeEach
    void fixture() {
        String name = "a17_" + UUID.randomUUID().toString().substring(0,23);
        db.sql("INSERT INTO users(username,password_hash) VALUES(?,?)").params(name,"fixture").update();
        owner = db.sql("SELECT id FROM users WHERE username=?").param(name).query(Long.class).single();
        key = new AiStreamJournal.Key(owner,UUID.randomUUID().toString(),UUID.randomUUID().toString());
        db.sql("INSERT INTO ai_conversations(id,owner_id,scope) VALUES(?,?,JSON_ARRAY())")
                .params(key.thread(),owner).update();
    }

    @AfterEach
    void removeOwnFixture() {
        if (key == null) return;
        db.sql("DELETE FROM ai_stream_events WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM ai_stream_runs WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM ai_conversations WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM users WHERE id=?").param(owner).update();
    }

    @Test
    void persistsAndReplaysOrderedMetadataAcrossRepositoryReplacement() {
        var journal = new AiStreamJournal(db,tx);
        assertTrue(journal.create(key,key.run()));
        assertFalse(journal.create(key,key.run()));
        assertThrows(ApiException.class, () -> journal.append(key,2,"started","{}"));
        journal.append(key,1,"queued","{}");
        journal.append(key,1,"queued","{}");
        journal.append(key,2,"answer","{}");
        var restored = new AiStreamJournal(db,tx);
        assertEquals("COMPLETED",restored.get(key).status());
        assertEquals(List.of("answer","complete"),restored.after(key,1).stream().map(AiStreamJournal.Frame::type).toList());
        assertEquals(restored.after(key,1),restored.after(key,1));
        assertEquals("{}",restored.after(key,1).getFirst().data());
        assertThrows(ApiException.class, () -> restored.get(new AiStreamJournal.Key(owner + 1,key.thread(),key.run())));
    }

    @Test
    void competingCancellationAndAnswerCommitOneTerminalTransition() throws Exception {
        var journal = new AiStreamJournal(db,tx);
        assertTrue(journal.create(key,key.run()));
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var answering = executor.submit(() -> { start.await(); journal.append(key,1,"answer","{}"); return null; });
            var cancelling = executor.submit(() -> { start.await(); journal.finish(key,"CANCELLED","TURN_CANCELLED"); return null; });
            start.countDown();
            answering.get(8,TimeUnit.SECONDS);
            cancelling.get(8,TimeUnit.SECONDS);
        }
        var recorded = journal.after(key,0).stream().map(AiStreamJournal.Frame::type).toList();
        if (journal.get(key).status().equals("CANCELLED")) assertEquals(List.of("error"),recorded);
        else assertEquals(List.of("answer","complete"),recorded);
    }
}
