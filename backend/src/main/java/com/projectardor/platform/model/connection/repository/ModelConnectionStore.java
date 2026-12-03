package com.projectardor.platform.model.connection.repository;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.domain.ModelConnectionStatus;

/**
 * Persistence for per-user provider connections. Every statement is scoped by {@code user_id},
 * so one account can never read or write another account's connection.
 */
@Repository
public class ModelConnectionStore {

    private final JdbcTemplate jdbc;

    public ModelConnectionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ModelConnection> find(UUID userId, ModelConnectionSource source) {
        return jdbc.query("""
                SELECT * FROM user_model_connections
                WHERE user_id = ? AND source = ?
                """, (rs, row) -> map(rs), userId, source.name()).stream().findFirst();
    }

    /**
     * Reads the connection and holds its row lock until the transaction ends. Two requests that
     * would exchange the same rotating refresh token are serialized this way, so only one of them
     * spends it.
     */
    public Optional<ModelConnection> findLocked(UUID userId, ModelConnectionSource source) {
        return jdbc.query("""
                SELECT * FROM user_model_connections
                WHERE user_id = ? AND source = ?
                FOR UPDATE
                """, (rs, row) -> map(rs), userId, source.name()).stream().findFirst();
    }

    public List<ModelConnection> findAll(UUID userId) {
        return jdbc.query("""
                SELECT * FROM user_model_connections
                WHERE user_id = ?
                ORDER BY source
                """, (rs, row) -> map(rs), userId);
    }

    public void save(ModelConnection connection) {
        jdbc.update("""
                INSERT INTO user_model_connections
                    (user_id, source, status, account_label, external_account_id, issued_client_id,
                     host_id, region, scopes, credential, credential_iv, credential_expires_at,
                     last_error, last_synced_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON CONFLICT (user_id, source) DO UPDATE SET
                    status = EXCLUDED.status,
                    account_label = EXCLUDED.account_label,
                    external_account_id = EXCLUDED.external_account_id,
                    issued_client_id = EXCLUDED.issued_client_id,
                    host_id = EXCLUDED.host_id,
                    region = EXCLUDED.region,
                    scopes = EXCLUDED.scopes,
                    credential = EXCLUDED.credential,
                    credential_iv = EXCLUDED.credential_iv,
                    credential_expires_at = EXCLUDED.credential_expires_at,
                    last_error = EXCLUDED.last_error,
                    last_synced_at = EXCLUDED.last_synced_at,
                    updated_at = CURRENT_TIMESTAMP
                """, statement -> {
            statement.setObject(1, connection.userId(), Types.OTHER);
            statement.setString(2, connection.source().name());
            statement.setString(3, connection.status().name());
            statement.setString(4, connection.accountLabel());
            statement.setString(5, connection.externalAccountId());
            statement.setString(6, connection.issuedClientId());
            statement.setString(7, connection.hostId());
            statement.setString(8, connection.region());
            statement.setString(9, String.join(" ", connection.scopes()));
            if (connection.encryptedCredential() == null) {
                statement.setNull(10, Types.BINARY);
                statement.setNull(11, Types.BINARY);
            } else {
                statement.setBytes(10, connection.encryptedCredential());
                statement.setBytes(11, connection.credentialIv());
            }
            if (connection.credentialExpiresAt() == null) statement.setNull(12, Types.TIMESTAMP_WITH_TIMEZONE);
            else statement.setObject(12, OffsetDateTime.ofInstant(connection.credentialExpiresAt(), ZoneOffset.UTC),
                    Types.TIMESTAMP_WITH_TIMEZONE);
            statement.setString(13, connection.lastError());
            if (connection.lastSyncedAt() == null) statement.setNull(14, Types.TIMESTAMP_WITH_TIMEZONE);
            else statement.setObject(14, OffsetDateTime.ofInstant(connection.lastSyncedAt(), ZoneOffset.UTC),
                    Types.TIMESTAMP_WITH_TIMEZONE);
        });
    }

    /** Records a failure reason without touching the credential, so a reconnect can still be tried. */
    public void markStatus(UUID userId, ModelConnectionSource source, ModelConnectionStatus status, String lastError) {
        jdbc.update("""
                UPDATE user_model_connections
                SET status = ?, last_error = ?, updated_at = CURRENT_TIMESTAMP
                WHERE user_id = ? AND source = ?
                """, status.name(), lastError, userId, source.name());
    }

    /** Clears the previous failure and records that the catalog and quota were read just now. */
    public void markSynced(UUID userId, ModelConnectionSource source) {
        jdbc.update("""
                UPDATE user_model_connections
                SET status = ?, last_error = NULL, last_synced_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP
                WHERE user_id = ? AND source = ?
                """, ModelConnectionStatus.ACTIVE.name(), userId, source.name());
    }

    /** Removes the stored credential but keeps the connection row so the UI can explain the state. */
    public void revoke(UUID userId, ModelConnectionSource source) {
        jdbc.update("""
                UPDATE user_model_connections
                SET status = ?, credential = NULL, credential_iv = NULL, credential_expires_at = NULL,
                    scopes = '', last_error = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE user_id = ? AND source = ?
                """, ModelConnectionStatus.REVOKED.name(), userId, source.name());
    }

    public void delete(UUID userId, ModelConnectionSource source) {
        jdbc.update("DELETE FROM user_model_connections WHERE user_id = ? AND source = ?", userId, source.name());
    }

    /** Visible for tests, which check how a persisted row is turned into a connection. */
    static ModelConnection map(java.sql.ResultSet rs) throws java.sql.SQLException {
        String scopes = rs.getString("scopes");
        List<String> parsed = new ArrayList<>();
        if (scopes != null && !scopes.isBlank()) {
            for (String scope : scopes.strip().split("\\s+")) {
                if (!scope.isBlank()) parsed.add(scope);
            }
        }
        return new ModelConnection(
                rs.getObject("user_id", UUID.class),
                ModelConnectionSource.valueOf(rs.getString("source")),
                ModelConnectionStatus.valueOf(rs.getString("status")),
                rs.getString("account_label"),
                rs.getString("external_account_id"),
                rs.getString("issued_client_id"),
                rs.getString("host_id"),
                rs.getString("region"),
                parsed,
                rs.getBytes("credential"),
                rs.getBytes("credential_iv"),
                instant(rs, "credential_expires_at"),
                rs.getString("last_error"),
                instant(rs, "last_synced_at"));
    }

    /**
     * Reads a timestamp column. The driver cannot map {@code timestamptz} to {@link Instant}
     * directly, so the value is read through the offset type it does support.
     */
    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        java.time.OffsetDateTime value = rs.getObject(column, java.time.OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
