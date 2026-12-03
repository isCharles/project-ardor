package com.projectardor.platform.model.connection.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.domain.ModelConnectionStatus;
import com.projectardor.platform.model.connection.repository.ModelConnectionStore;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

import tools.jackson.databind.ObjectMapper;

/**
 * Owns the per-user provider connections. Credentials are encrypted with the owning user's id as
 * additional authenticated data, so decryption fails for any other user even if a row is copied.
 */
@Service
public class ModelConnectionService {

    private final ModelConnectionStore store;
    private final ApiKeyCipher cipher;
    private final ObjectMapper mapper;
    private final CodexOAuthService codexOauth;
    private final ModelConnectionGrantService grants;
    private final TransactionTemplate transactions;

    public ModelConnectionService(ModelConnectionStore store, ApiKeyCipher cipher, ObjectMapper mapper,
            CodexOAuthService codexOauth) {
        this(store, cipher, mapper, codexOauth, null, null);
    }

    public ModelConnectionService(ModelConnectionStore store, ApiKeyCipher cipher, ObjectMapper mapper,
            CodexOAuthService codexOauth, ModelConnectionGrantService grants) {
        this(store, cipher, mapper, codexOauth, grants, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ModelConnectionService(ModelConnectionStore store, ApiKeyCipher cipher, ObjectMapper mapper,
            CodexOAuthService codexOauth, ModelConnectionGrantService grants,
            PlatformTransactionManager transactionManager) {
        this.store = store;
        this.cipher = cipher;
        this.mapper = mapper;
        this.codexOauth = codexOauth;
        this.grants = grants;
        this.transactions = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    /**
     * The signed grant that lets the bridge act for this user. It carries only that user's own
     * provider credentials, so one account can never spend another account's quota.
     */
    public String grantFor(UUID userId) {
        if (grants == null || !grants.enabled()) return null;
        Map<ModelConnectionSource, String> credentials = new java.util.LinkedHashMap<>();
        codexCredential(userId)
                .ifPresent(credential -> credentials.put(ModelConnectionSource.CODEX, credential.accessToken()));
        qoderCredential(userId)
                .ifPresent(credential -> credentials.put(ModelConnectionSource.QODER, credential.personalAccessToken()));
        if (credentials.isEmpty()) return null;
        return grants.issue(userId, credentials);
    }

    @Transactional(readOnly = true)
    public List<ModelConnection> connections(UUID userId) {
        return store.findAll(userId);
    }

    @Transactional(readOnly = true)
    public Optional<ModelConnection> connection(UUID userId, ModelConnectionSource source) {
        return store.find(userId, source);
    }

    @Transactional(readOnly = true)
    public Optional<ModelConnection> usable(UUID userId, ModelConnectionSource source) {
        return store.find(userId, source).filter(ModelConnection::usable);
    }

    /**
     * The Codex credential of this user. An expired access token is refreshed with the rotating
     * refresh token, so a long-running session keeps working without asking the user again.
     *
     * <p>The refresh token rotates, so only one exchange of it can succeed. The row is read
     * under a lock for the whole exchange, so a second request waits and then finds the
     * credential the first one stored instead of failing on a spent token.
     */
    public Optional<CodexCredential> codexCredential(UUID userId) {
        if (transactions == null) return codexCredentialWithoutLock(userId);
        return transactions.execute(status -> codexCredentialWithoutLock(userId));
    }

    private Optional<CodexCredential> codexCredentialWithoutLock(UUID userId) {
        var connection = store.findLocked(userId, ModelConnectionSource.CODEX)
                .filter(ModelConnection::hasCredential);
        if (connection.isEmpty()) return Optional.empty();
        var credential = decrypt(userId, connection.get(), CodexCredential.class);
        if (credential.isEmpty()) return Optional.empty();
        CodexCredential current = credential.get();
        if (!current.expired(java.time.Instant.now().getEpochSecond())) {
            return Optional.of(current);
        }
        var refreshed = codexOauth.refresh(userId, current);
        if (refreshed.isEmpty()) {
            store.markStatus(userId, ModelConnectionSource.CODEX, ModelConnectionStatus.ERROR,
                    "授权已失效，请重新授权");
            return Optional.empty();
        }
        storeCodex(userId, refreshed.get(), connection.get().accountLabel());
        return refreshed;
    }

    @Transactional(readOnly = true)
    public Optional<QoderCredential> qoderCredential(UUID userId) {
        return store.find(userId, ModelConnectionSource.QODER)
                .filter(ModelConnection::hasCredential)
                .flatMap(connection -> decrypt(userId, connection, QoderCredential.class));
    }

    @Transactional
    public void storeCodex(UUID userId, CodexCredential credential, String accountLabel) {
        byte[] plaintext = mapper.writeValueAsString(credential).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ApiKeyCipher.EncryptedValue encrypted = cipher.encrypt(userId, new String(plaintext, java.nio.charset.StandardCharsets.UTF_8));
        ModelConnection existing = store.find(userId, ModelConnectionSource.CODEX).orElse(null);
        store.save(new ModelConnection(userId, ModelConnectionSource.CODEX, ModelConnectionStatus.ACTIVE,
                accountLabel, credential.accountId(), credential.clientId(), credential.hostId(), "GLOBAL",
                credential.scopes(), encrypted.ciphertext(), encrypted.iv(),
                credential.expiresAtEpochSecond() == null ? null
                        : Instant.ofEpochSecond(credential.expiresAtEpochSecond()),
                null, existing == null ? null : existing.lastSyncedAt()));
    }

    @Transactional
    public void storeQoder(UUID userId, QoderCredential credential, String accountLabel) {
        byte[] plaintext = mapper.writeValueAsString(credential).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ApiKeyCipher.EncryptedValue encrypted = cipher.encrypt(userId, new String(plaintext, java.nio.charset.StandardCharsets.UTF_8));
        ModelConnection existing = store.find(userId, ModelConnectionSource.QODER).orElse(null);
        store.save(new ModelConnection(userId, ModelConnectionSource.QODER, ModelConnectionStatus.ACTIVE,
                accountLabel, null, null, null, credential.effectiveRegion(), List.of(),
                encrypted.ciphertext(), encrypted.iv(), null, null,
                existing == null ? null : existing.lastSyncedAt()));
    }

    @Transactional
    public void markSynced(UUID userId, ModelConnectionSource source) {
        store.markSynced(userId, source);
    }

    @Transactional
    public void markError(UUID userId, ModelConnectionSource source, String reason) {
        store.markStatus(userId, source, ModelConnectionStatus.ERROR, truncate(reason));
    }

    @Transactional
    public void markRevoked(UUID userId, ModelConnectionSource source) {
        store.revoke(userId, source);
    }

    private <T> Optional<T> decrypt(UUID userId, ModelConnection connection, Class<T> type) {
        try {
            String plaintext = cipher.decrypt(userId, connection.encryptedCredential(), connection.credentialIv());
            return Optional.of(mapper.readValue(plaintext, type));
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    private static String truncate(String reason) {
        if (reason == null) return null;
        return reason.length() <= 200 ? reason : reason.substring(0, 200);
    }
}
