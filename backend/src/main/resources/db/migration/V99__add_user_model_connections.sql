-- Per-user provider connections. A user may hold one connection per source (Codex, Qoder).
-- The credential is encrypted server side with the owning user's id as additional authenticated
-- data, so a row can only ever be unlocked by the user it belongs to.
CREATE TABLE user_model_connections (
    user_id UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    source VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    account_label VARCHAR(320),
    external_account_id VARCHAR(320),
    issued_client_id VARCHAR(200),
    host_id VARCHAR(200),
    region VARCHAR(16) NOT NULL DEFAULT 'GLOBAL',
    scopes TEXT NOT NULL DEFAULT '',
    credential BYTEA,
    credential_iv BYTEA,
    credential_expires_at TIMESTAMPTZ,
    last_error VARCHAR(200),
    last_synced_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, source),
    CONSTRAINT ck_user_model_connections_source
        CHECK (source IN ('CODEX', 'QODER')),
    CONSTRAINT ck_user_model_connections_status
        CHECK (status IN ('PENDING', 'ACTIVE', 'ERROR', 'REVOKED')),
    CONSTRAINT ck_user_model_connections_region
        CHECK (region IN ('GLOBAL', 'CN'))
);

-- One-time authorization transactions. The raw state value is never stored: only its SHA-256
-- hash, so a leaked row cannot be replayed as a callback. The session hash binds the callback to
-- the browser session that started the connection.
CREATE TABLE model_connection_states (
    state_hash CHAR(64) PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    source VARCHAR(16) NOT NULL,
    session_hash CHAR(64) NOT NULL,
    code_verifier BYTEA NOT NULL,
    code_verifier_iv BYTEA NOT NULL,
    nonce VARCHAR(200) NOT NULL,
    redirect_uri TEXT NOT NULL,
    app_origin TEXT NOT NULL DEFAULT '',
    issued_client_id VARCHAR(200),
    host_id VARCHAR(200),
    consumed BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_model_connection_states_source
        CHECK (source IN ('CODEX', 'QODER'))
);

CREATE INDEX ix_model_connection_states_expires ON model_connection_states (expires_at);
CREATE INDEX ix_model_connection_states_user ON model_connection_states (user_id, source);
