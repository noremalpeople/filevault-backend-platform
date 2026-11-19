package com.filevault.ai;

import com.filevault.storage.LocalStorage;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

/** Enforces one AI worker per MySQL schema, bound to the private storage identity. */
@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "filevault.ai.enabled", havingValue = "true")
@DependsOnDatabaseInitialization
class AiDeployment implements AutoCloseable {
    static final String LOCK_NAME_SQL = "CONCAT('fv-ai:', SHA2(DATABASE(),224))";
    private static final String MARKER = ".filevault-ai-storage-id";
    private static final String BUSY = "FILEVAULT_AI_DB_IN_USE: another AI process owns this MySQL schema.";
    private static final String MISMATCH = "FILEVAULT_AI_STORAGE_MISMATCH: the schema is paired with another private storage.";
    private final DataSource source;
    private final Path marker;
    private Session current;
    private boolean stopped;

    record Session(Connection connection, JdbcClient database, String lockName) { }

    @Autowired
    AiDeployment(DataSourceProperties settings, LocalStorage storage) {
        this(dedicatedConnection(settings), storage.root());
    }

    AiDeployment(DataSource source, Path root) {
        this.source = source;
        this.marker = root.resolve(MARKER);
        current = connect();
    }

    private static DataSource dedicatedConnection(DataSourceProperties settings) {
        var source = new DriverManagerDataSource(settings.determineUrl(), settings.determineUsername(),
                settings.determinePassword());
        var properties = new Properties();
        properties.setProperty("autoReconnect", "false");
        source.setConnectionProperties(properties);
        return source;
    }

    void runBatch(Consumer<AiRepository> batch) {
        var session = session();
        try {
            // Query and mutate jobs on the actual lock-owning session. Loss during a batch
            // makes its remaining SQL fail rather than continuing via a pooled connection.
            batch.accept(new AiRepository(session.database()));
        } catch (DataAccessException lost) {
            discard(session);
            throw lost;
        }
    }

    private synchronized Session session() {
        if (stopped) throw new IllegalStateException("The FileVault AI dispatcher has stopped.");
        if (current != null) {
            try {
                var held = current.database().sql("SELECT COALESCE(IS_USED_LOCK(?)=CONNECTION_ID(),0)")
                        .param(current.lockName()).query(Integer.class).single();
                if (held == 1) return current;
            } catch (DataAccessException lost) {
                // JDBC interruption releases the lock on MySQL. Try a new session only between batches.
            }
            discard(current);
        }
        current = connect();
        return current;
    }

    private Session connect() {
        Connection connection = null;
        boolean connected = false;
        try {
            connection = source.getConnection();
            var database = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            database.sql("SET time_zone = '+00:00'").update();
            var name = database.sql("SELECT " + LOCK_NAME_SQL).query(String.class).single();
            var acquired = database.sql("SELECT COALESCE(GET_LOCK(?,0),0)").param(name).query(Integer.class).single();
            if (acquired != 1) throw new IllegalStateException(BUSY);
            bind(database);
            connected = true;
            return new Session(connection, database, name);
        } catch (IOException | SQLException failure) {
            throw new IllegalStateException("FILEVAULT_AI_GUARD_UNAVAILABLE: could not establish database/storage binding.",
                    failure);
        } finally {
            if (!connected) closeConnection(connection);
        }
    }

    private void bind(JdbcClient database) throws IOException {
        var registered = database.sql("SELECT storage_id FROM ai_storage_binding WHERE singleton=1")
                .query(String.class).optional();
        if (registered.isPresent() && Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(MISMATCH);
        }
        if (registered.isEmpty() && Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            var identity = ByteBuffer.wrap(UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
            try (var file = FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                while (identity.hasRemaining()) file.write(identity);
                file.force(true);
            }
        }
        var identity = readMarker();
        if (registered.isPresent()) {
            if (!registered.get().equals(identity)) throw new IllegalStateException(MISMATCH);
        } else {
            database.sql("INSERT INTO ai_storage_binding(singleton,storage_id) VALUES (1,?)").param(identity).update();
        }
    }

    private String readMarker() throws IOException {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("FILEVAULT_AI_STORAGE_MARKER_INVALID: expected a regular identity file.");
        }
        var buffer = ByteBuffer.allocate(37);
        try (var file = FileChannel.open(marker, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (buffer.hasRemaining() && file.read(buffer) > 0) {
                // Stop after the expected UUID plus one byte; never read arbitrary user data.
            }
        }
        var identity = new String(buffer.array(), 0, buffer.position(), StandardCharsets.US_ASCII);
        if (!identity.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IllegalStateException("FILEVAULT_AI_STORAGE_MARKER_INVALID: expected a storage UUID.");
        }
        return identity;
    }

    private synchronized void discard(Session session) {
        if (current == session) {
            current = null;
            closeConnection(session.connection());
        }
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        stopped = true;
        if (current != null) discard(current);
    }

    private static void closeConnection(Connection connection) {
        if (connection == null) return;
        try {
            // This connection is not pooled. Closing it releases the MySQL named lock.
            connection.close();
        } catch (SQLException ignored) {
            // MySQL also releases the lock when the underlying session ends.
        }
    }
}
