package com.projectardor.platform.model.connection.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;

/**
 * The credential timestamps live in {@code timestamptz} columns, which the driver cannot map to
 * {@link Instant}. Reading them through the offset type is what keeps a saved connection
 * loadable.
 */
class ModelConnectionStoreMappingTests {

    @Test
    void aTimestampColumnIsReadThroughTheOffsetType() throws Exception {
        Instant expiresAt = Instant.parse("2027-01-02T03:04:05.678Z");
        Instant syncedAt = Instant.parse("2026-12-03T09:00:00Z");
        var rs = mock(ResultSet.class);
        when(rs.getObject("user_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(rs.getString("source")).thenReturn("CODEX");
        when(rs.getString("status")).thenReturn("ACTIVE");
        when(rs.getString("scopes")).thenReturn("");
        when(rs.getObject("credential_expires_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        when(rs.getObject("last_synced_at", OffsetDateTime.class))
                .thenReturn(OffsetDateTime.ofInstant(syncedAt, ZoneOffset.UTC));

        var row = ModelConnectionStore.map(rs);

        assertThat(row.credentialExpiresAt()).isEqualTo(expiresAt);
        assertThat(row.lastSyncedAt()).isEqualTo(syncedAt);
    }

    @Test
    void aMissingTimestampIsReadAsAbsent() throws Exception {
        var rs = mock(ResultSet.class);
        when(rs.getObject("user_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(rs.getString("source")).thenReturn("QODER");
        when(rs.getString("status")).thenReturn("ACTIVE");
        when(rs.getString("scopes")).thenReturn("");
        when(rs.getObject("credential_expires_at", OffsetDateTime.class)).thenReturn(null);
        when(rs.getObject("last_synced_at", OffsetDateTime.class)).thenReturn(null);

        var row = ModelConnectionStore.map(rs);

        assertThat(row.credentialExpiresAt()).isNull();
        assertThat(row.lastSyncedAt()).isNull();
    }

    @Test
    void theDriverIsNeverAskedForAnInstant() throws Exception {
        var rs = mock(ResultSet.class);
        when(rs.getObject("user_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(rs.getString("source")).thenReturn("CODEX");
        when(rs.getString("status")).thenReturn("ACTIVE");
        when(rs.getString("scopes")).thenReturn("");

        ModelConnectionStore.map(rs);

        org.mockito.Mockito.verify(rs, org.mockito.Mockito.never())
                .getObject(anyString(), org.mockito.ArgumentMatchers.eq(Instant.class));
    }
}
