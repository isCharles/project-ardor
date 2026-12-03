package com.projectardor.platform.model.connection.repository;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.projectardor.platform.model.connection.domain.ModelConnectionSource;

/**
 * One-time authorization transactions. The raw {@code state} is never stored: rows hold only its
 * SHA-256 hash, so a database leak cannot be replayed as a callback. Consumption is a single
 * conditional update, so two concurrent callbacks cannot both win.
 */
@Repository
public class ModelConnectionStateStore {

    private final JdbcTemplate jdbc;

    public ModelConnectionStateStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String stateHash, UUID userId, ModelConnectionSource source, String sessionHash,
            byte[] codeVerifier, byte[] codeVerifierIv, String nonce, String redirectUri, String appOrigin,
            String issuedClientId, String hostId, Instant expiresAt) {
        jdbc.update("""
                INSERT INTO model_connection_states
                    (state_hash, user_id, source, session_hash, code_verifier, code_verifier_iv,
                     nonce, redirect_uri, app_origin, issued_client_id, host_id, consumed, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE, CURRENT_TIMESTAMP, ?)
                """, statement -> {
            statement.setString(1, stateHash);
            statement.setObject(2, userId, Types.OTHER);
            statement.setString(3, source.name());
            statement.setString(4, sessionHash);
            statement.setBytes(5, codeVerifier);
            statement.setBytes(6, codeVerifierIv);
            statement.setString(7, nonce);
            statement.setString(8, redirectUri);
            statement.setString(9, appOrigin);
            statement.setString(10, issuedClientId);
            statement.setString(11, hostId);
            statement.setTimestamp(12, java.sql.Timestamp.from(expiresAt));
        });
    }

    /**
     * Claims a pending transaction. Returns empty when the state is unknown, already consumed or
     * expired, so a replayed callback cannot exchange a second code.
     */
    public Optional<PendingAuthorization> consume(String stateHash, Instant now) {
        return jdbc.query("""
                UPDATE model_connection_states
                SET consumed = TRUE
                WHERE state_hash = ? AND consumed = FALSE AND expires_at > ?
                RETURNING user_id, source, session_hash, code_verifier, code_verifier_iv, nonce,
                          redirect_uri, app_origin, issued_client_id, host_id
                """, (rs, row) -> new PendingAuthorization(
                        rs.getObject("user_id", UUID.class),
                        ModelConnectionSource.valueOf(rs.getString("source")),
                        rs.getString("session_hash"),
                        rs.getBytes("code_verifier"),
                        rs.getBytes("code_verifier_iv"),
                        rs.getString("nonce"),
                        rs.getString("redirect_uri"),
                        rs.getString("app_origin"),
                        rs.getString("issued_client_id"),
                        rs.getString("host_id")), stateHash, java.sql.Timestamp.from(now)).stream().findFirst();
    }

    public void deleteExpired(Instant now) {
        jdbc.update("DELETE FROM model_connection_states WHERE expires_at <= ?", java.sql.Timestamp.from(now));
    }

    /** The page the user came from, so a failed callback can still return to the app. */
    public Optional<String> peekAppOrigin(String stateHash) {
        return jdbc.query("SELECT app_origin FROM model_connection_states WHERE state_hash = ?",
                (rs, row) -> rs.getString("app_origin"), stateHash).stream().findFirst();
    }

    public void deleteForUser(UUID userId) {
        jdbc.update("DELETE FROM model_connection_states WHERE user_id = ?", userId);
    }

    public record PendingAuthorization(UUID userId, ModelConnectionSource source, String sessionHash,
            byte[] codeVerifier, byte[] codeVerifierIv, String nonce, String redirectUri, String appOrigin,
            String issuedClientId, String hostId) {
    }

    /** Only used by diagnostics and tests. */
    public List<String> pendingStates(UUID userId) {
        return jdbc.queryForList("SELECT state_hash FROM model_connection_states WHERE user_id = ?",
                String.class, userId);
    }
}
