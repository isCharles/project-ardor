package com.projectardor.platform.model.connection.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.domain.ModelConnectionStatus;

/**
 * Real PostgreSQL contract for the credential timestamps.
 *
 * <p>The columns are {@code timestamptz}. The driver cannot map that type to {@link Instant}
 * directly, so reading a saved connection used to fail on every load. Each test uses its own
 * throwaway schema on an isolated acceptance database.
 */
@EnabledIfEnvironmentVariable(named = "ARDOR_ACCEPTANCE_DISPOSABLE_DB", matches = "true")
class ModelConnectionStoreTimestampTests {

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;
    private String schema;
    private ModelConnectionStore store;

    @BeforeEach
    void prepare() throws Exception {
        String url = System.getenv().getOrDefault("ARDOR_FENCING_TEST_JDBC_URL",
                "jdbc:postgresql://127.0.0.1:5432/ardor");
        // Dedicated acceptance credentials only. Do not consume arbitrary application credentials.
        var connection = DriverManager.getConnection(url, "ardor",
                System.getenv().getOrDefault("ARDOR_FENCING_TEST_JDBC_PASSWORD", "acceptance-only"));
        dataSource = new SingleConnectionDataSource(connection, true);
        jdbc = new JdbcTemplate(dataSource);
        schema = "ardor_conn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.execute("CREATE SCHEMA " + schema);
        jdbc.execute("SET search_path TO " + schema);
        jdbc.execute("""
                CREATE TABLE user_model_connections (
                    user_id UUID NOT NULL,
                    source VARCHAR(32) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    account_label VARCHAR(255),
                    external_account_id VARCHAR(255),
                    issued_client_id VARCHAR(255),
                    host_id VARCHAR(255),
                    region VARCHAR(32),
                    scopes TEXT NOT NULL DEFAULT '',
                    credential BYTEA,
                    credential_iv BYTEA,
                    credential_expires_at TIMESTAMPTZ,
                    last_error TEXT,
                    last_synced_at TIMESTAMPTZ,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (user_id, source)
                )
                """);
        store = new ModelConnectionStore(jdbc);
    }

    @AfterEach
    void cleanup() {
        try {
            if (jdbc != null) {
                jdbc.execute("SET search_path TO public");
                jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        } finally {
            if (dataSource != null) dataSource.destroy();
        }
    }

    private ModelConnection connection(UUID user, ModelConnectionSource source, Instant expiresAt, Instant syncedAt) {
        return new ModelConnection(user, source, ModelConnectionStatus.ACTIVE, "user@example.com", "account-1",
                "client", "host", "GLOBAL", List.of(), new byte[] {1, 2, 3}, new byte[] {4, 5, 6},
                expiresAt, null, syncedAt);
    }

    @Test
    void readsBackTheExpirationTimeOfAStoredCredential() {
        UUID user = UUID.randomUUID();
        Instant expiresAt = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        store.save(connection(user, ModelConnectionSource.CODEX, expiresAt,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));

        var stored = store.find(user, ModelConnectionSource.CODEX);

        assertThat(stored).isPresent();
        assertThat(stored.get().credentialExpiresAt()).isEqualTo(expiresAt);
        assertThat(stored.get().lastSyncedAt()).isNotNull();
    }

    @Test
    void aRowWithoutTimestampsIsReadWithoutFailing() {
        UUID user = UUID.randomUUID();
        store.save(connection(user, ModelConnectionSource.QODER, null, null));

        var stored = store.find(user, ModelConnectionSource.QODER);

        assertThat(stored).isPresent();
        assertThat(stored.get().credentialExpiresAt()).isNull();
        assertThat(stored.get().lastSyncedAt()).isNull();
    }

    @Test
    void theStoredValueIsTheSameInstantInEveryTimeZone() {
        UUID user = UUID.randomUUID();
        Instant expiresAt = Instant.parse("2027-01-02T03:04:05.678Z");
        store.save(connection(user, ModelConnectionSource.CODEX, expiresAt, null));

        var stored = jdbc.queryForObject(
                "SELECT credential_expires_at FROM user_model_connections WHERE user_id = ?",
                (rs, row) -> rs.getObject("credential_expires_at", OffsetDateTime.class), user);

        assertThat(stored.toInstant()).isEqualTo(expiresAt);
        assertThat(stored.toInstant()).isEqualTo(OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC).toInstant());
    }

    @Test
    void everyConnectionOfAUserIsListedWithItsTimestamps() {
        UUID user = UUID.randomUUID();
        store.save(connection(user, ModelConnectionSource.CODEX, Instant.parse("2027-01-02T03:04:05Z"), null));
        store.save(connection(user, ModelConnectionSource.QODER, null, Instant.parse("2027-01-02T03:04:05Z")));

        var all = store.findAll(user);

        assertThat(all).hasSize(2);
        assertThat(all).allSatisfy(row -> assertThat(row.credentialExpiresAt() == null
                || row.lastSyncedAt() == null).isTrue());
    }
}
