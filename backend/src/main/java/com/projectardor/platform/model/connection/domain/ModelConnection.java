package com.projectardor.platform.model.connection.domain;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * One user's connection to a provider. The credential stays encrypted: only the owning service
 * can decrypt it, because {@link com.projectardor.platform.model.llm.security.ApiKeyCipher} binds
 * the ciphertext to the user's id.
 */
public record ModelConnection(
        UUID userId,
        ModelConnectionSource source,
        ModelConnectionStatus status,
        String accountLabel,
        String externalAccountId,
        String issuedClientId,
        String hostId,
        String region,
        List<String> scopes,
        byte[] encryptedCredential,
        byte[] credentialIv,
        Instant credentialExpiresAt,
        String lastError,
        Instant lastSyncedAt) {

    public ModelConnection {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        encryptedCredential = encryptedCredential == null ? null : Arrays.copyOf(encryptedCredential, encryptedCredential.length);
        credentialIv = credentialIv == null ? null : Arrays.copyOf(credentialIv, credentialIv.length);
    }

    public boolean hasCredential() {
        return encryptedCredential != null && encryptedCredential.length > 0
                && credentialIv != null && credentialIv.length > 0;
    }

    public boolean usable() {
        return status == ModelConnectionStatus.ACTIVE && hasCredential();
    }
}
