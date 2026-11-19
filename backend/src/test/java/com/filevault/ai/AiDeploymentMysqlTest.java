package com.filevault.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.filevault.FileVaultApplication;
import com.filevault.storage.LocalStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named = "FILEVAULT_IT", matches = "true")
class AiDeploymentMysqlTest {
    @TempDir
    private static Path fixture;

    private static DriverManagerDataSource source;
    private static JdbcClient db;
    private static Path root;
    private static String storageId;
    private long owner;
    private AiRepository.Ref file;
    private String job;

    @BeforeAll
    static void migrateDedicatedTestSchema() throws IOException {
        var port = System.getenv().getOrDefault("FILEVAULT_DB_PORT", "3308");
        source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + port
                + "/filevault_ai_it?connectionTimeZone=UTC&connectTimeout=3000&socketTimeout=5000",
                System.getenv().getOrDefault("FILEVAULT_DB_USER", "filevault_app"),
                System.getenv("FILEVAULT_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = JdbcClient.create(source);
        assertEquals(0, db.sql("SELECT COUNT(*) FROM ai_storage_binding").query(Integer.class).single(),
                "The dedicated filevault_ai_it schema must have no deployment binding before tests.");
        root = new LocalStorage(fixture.resolve("primary").toString()).root();
        try (var deployment = new AiDeployment(source, root)) {
            storageId = db.sql("SELECT storage_id FROM ai_storage_binding WHERE singleton=1").query(String.class).single();
        }
    }

    @AfterAll
    static void removeOnlyBindingCreatedByTheseTests() {
        if (storageId != null) {
            db.sql("DELETE FROM ai_storage_binding WHERE singleton=1 AND storage_id=?").param(storageId).update();
        }
    }

    @BeforeEach
    void createOwnedJob() {
        var user = "deploy_" + id().substring(0, 20);
        db.sql("INSERT INTO users(username,password_hash) VALUES (?,?)").params(user, "fixture").update();
        owner = db.sql("SELECT id FROM users WHERE username=?").param(user).query(Long.class).single();
        var object = id();
        file = new AiRepository.Ref(id(), "a".repeat(64));
        job = id();
        db.sql("""
                INSERT INTO file_objects(id,owner_id,storage_key,sha256,size_bytes,media_type)
                VALUES (?,?,?,?,?,?)
                """).params(object, owner, id(), file.version(), 15, "text/plain").update();
        db.sql("INSERT INTO user_files(id,owner_id,object_id,display_name,media_type) VALUES (?,?,?,?,?)")
                .params(file.fileId(), owner, object, "fixture.txt", "text/plain").update();
        new AiRepository(db).enqueue(job, owner, file, false);
    }

    @AfterEach
    void removeOnlyRowsCreatedByThisTest() {
        if (owner == 0) return;
        db.sql("DELETE FROM ai_index_jobs WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM user_files WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM file_objects WHERE owner_id=?").param(owner).update();
        db.sql("DELETE FROM users WHERE id=?").param(owner).update();
    }

    @Test
    void singleInstanceClaimsAndCompletesExactlyOneJobForTheFileVersion() {
        try (var deployment = new AiDeployment(source, root)) {
            deployment.runBatch(jobs -> {
                assertTrue(jobs.due().stream().anyMatch(row -> row.id().equals(job)));
                var token = id();
                assertTrue(jobs.claim(job, token));
                assertFalse(jobs.claim(job, id()));
                jobs.done(job, token, "SUCCEEDED", null, 1, "fixture-index");
                jobs.enqueue(id(), owner, file, false);
                assertEquals(job, jobs.version(owner, file).id());
                assertEquals("SUCCEEDED", jobs.ownJob(owner, job).state());
                assertEquals(1, jobs.ownJob(owner, job).attempts());
            });
        }
    }

    @Test
    void sameStorageDoesNotAllowAnotherActiveWorkerOnTheSchema() {
        try (var deployment = new AiDeployment(source, root)) {
            var conflict = assertThrows(IllegalStateException.class, () -> new AiDeployment(source, root));
            assertTrue(conflict.getMessage().contains("FILEVAULT_AI_DB_IN_USE"));
            var otherSession = new AiRepository(db);
            assertTrue(otherSession.due().isEmpty());
            assertFalse(otherSession.claim(job, id()));
            assertEquals(0, otherSession.ownJob(owner, job).attempts());
            deployment.runBatch(jobs -> assertTrue(jobs.claim(job, id())));
        }
    }

    @Test
    void realSecondApplicationWithDifferentStorageIsRefusedBeforeAnyClaim() throws IOException {
        var other = new LocalStorage(Files.createDirectory(fixture.resolve("other")).toString()).root();
        try (var first = startWebApp(root)) {
            var collision = assertThrows(RuntimeException.class, () -> startWebApp(other).close());
            assertTrue(hasMessage(collision, "FILEVAULT_AI_DB_IN_USE"));
            assertEquals("PENDING", new AiRepository(db).ownJob(owner, job).state());
        }
        var incompatible = assertThrows(RuntimeException.class, () -> startWebApp(other).close());
        assertTrue(hasMessage(incompatible, "FILEVAULT_AI_STORAGE_MISMATCH"));
        assertEquals(0, new AiRepository(db).ownJob(owner, job).attempts());
        assertTrue(Files.notExists(other.resolve(".filevault-ai-storage-id")));
    }

    @Test
    void reopensSameStorageAndRecoversOnlyAfterLeaseExpiry() {
        var oldToken = id();
        try (var first = new AiDeployment(source, root)) {
            first.runBatch(jobs -> assertTrue(jobs.claim(job, oldToken)));
        }
        try (var restarted = new AiDeployment(source, root)) {
            restarted.runBatch(jobs -> {
                assertFalse(jobs.claim(job, id()));
                assertEquals("RUNNING", jobs.ownJob(owner, job).state());
            });
            db.sql("UPDATE ai_index_jobs SET lease_until=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(6)) WHERE id=? AND owner_id=?")
                    .params(job, owner).update();
            restarted.runBatch(jobs -> {
                assertTrue(jobs.due().stream().anyMatch(row -> row.id().equals(job)));
                var freshToken = id();
                assertTrue(jobs.claim(job, freshToken));
                jobs.done(job, oldToken, "SUCCEEDED", null, 99, "stale");
                assertEquals("RUNNING", jobs.ownJob(owner, job).state());
                jobs.done(job, freshToken, "SUCCEEDED", null, 1, "recovered");
                var saved = jobs.ownJob(owner, job);
                assertEquals(2, saved.attempts());
                assertEquals("SUCCEEDED", saved.state());
                assertEquals(1, saved.chunks());
            });
        }
    }

    @Test
    void failedAttemptHonorsBackoffWhileTheStorageBindingRemainsActive() {
        try (var deployment = new AiDeployment(source, root)) {
            deployment.runBatch(jobs -> {
                var token = id();
                assertTrue(jobs.claim(job, token));
                jobs.done(job, token, "PENDING", "AI_UNAVAILABLE", 0, null);
                assertFalse(jobs.claim(job, id()));
                assertEquals("PENDING", jobs.ownJob(owner, job).state());
            });
        }
    }

    @Test
    void lostSqlSessionCannotProcessJobsWhileAnotherProcessOwnsTheLock() {
        try (var disconnected = new AiDeployment(source, root)) {
            var holder = db.sql("SELECT IS_USED_LOCK(CONCAT('fv-ai:', SHA2(DATABASE(),224)))")
                    .query(Long.class).single();
            db.sql("KILL CONNECTION " + holder).update();
            try (var replacement = new AiDeployment(source, root)) {
                var failure = assertThrows(IllegalStateException.class,
                        () -> disconnected.runBatch(jobs -> fail("A displaced worker must not execute jobs")));
                assertTrue(failure.getMessage().contains("FILEVAULT_AI_DB_IN_USE"));
                replacement.runBatch(jobs -> assertTrue(jobs.claim(job, id())));
            }
        }
    }

    private static ConfigurableApplicationContext startWebApp(Path storage) {
        return new SpringApplicationBuilder(FileVaultApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + source.getUrl(),
                        "--spring.datasource.username=" + source.getUsername(),
                        "--spring.datasource.password=" + source.getPassword(),
                        "--filevault.storage-root=" + storage, "--filevault.ai.enabled=true",
                        "--filevault.ai.key=" + UUID.randomUUID(),
                        "--filevault.ai.poll-ms=3600000", "--filevault.maintenance.enabled=false",
                        "--filevault.upload-cleanup-enabled=false");
    }

    private static boolean hasMessage(Throwable error, String code) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(code)) return true;
        }
        return false;
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
