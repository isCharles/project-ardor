package com.projectardor.platform.model.connection.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.domain.ModelConnectionStatus;
import com.projectardor.platform.model.connection.repository.ModelConnectionStore;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

class ModelConnectionServiceTests {

    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private ApiKeyCipher cipher() {
        return new ApiKeyCipher(KEY);
    }

    private ModelConnectionService service(ModelConnectionStore store) {
        return new ModelConnectionService(store, cipher(), new tools.jackson.databind.ObjectMapper(),
                mock(CodexOAuthService.class));
    }

    @Test
    void storesTheCredentialEncryptedAndReadsItBackForItsOwner() {
        var store = mock(ModelConnectionStore.class);
        var service = service(store);
        UUID user = UUID.randomUUID();
        var credential = new CodexCredential("access-token", "refresh-token", "id-token", "Bearer",
                4_000_000_000L, List.of("chatgpt.tokens.use.direct"), "oaiapp_fixture", "urn:uuid:host",
                "account-1", "user@example.com");

        service.storeCodex(user, credential, "user@example.com");

        var captor = org.mockito.ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).save(captor.capture());
        ModelConnection saved = captor.getValue();
        assertThat(saved.encryptedCredential()).isNotNull();
        assertThat(new String(saved.encryptedCredential(), StandardCharsets.UTF_8))
                .doesNotContain("access-token");
        assertThat(saved.status()).isEqualTo(ModelConnectionStatus.ACTIVE);
        assertThat(saved.externalAccountId()).isEqualTo("account-1");
        assertThat(saved.issuedClientId()).isEqualTo("oaiapp_fixture");

        // The store hands the row back; the owner decrypts it.
        when(store.findLocked(eq(user), eq(ModelConnectionSource.CODEX))).thenReturn(Optional.of(saved));
        assertThat(service.codexCredential(user)).map(CodexCredential::accessToken).contains("access-token");
    }

    @Test
    void anotherUserCannotDecryptTheStoredCredential() {
        var store = mock(ModelConnectionStore.class);
        var service = service(store);
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var credential = new CodexCredential("access-token", null, null, "Bearer", null,
                List.of(), "client", "host", "account-1", "user@example.com");
        service.storeCodex(owner, credential, "user@example.com");

        var captor = org.mockito.ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).save(captor.capture());
        ModelConnection saved = captor.getValue();
        when(store.findLocked(eq(other), eq(ModelConnectionSource.CODEX))).thenReturn(Optional.of(saved));

        // The cipher binds the ciphertext to the owning user, so a different user reads nothing.
        assertThat(service.codexCredential(other)).isEmpty();
    }

    @Test
    void keepsTheQoderTokenEncryptedAndRemembersItsRegion() {
        var store = mock(ModelConnectionStore.class);
        var service = service(store);
        UUID user = UUID.randomUUID();

        service.storeQoder(user, new QoderCredential("qoder-token", "CN"), "Qoder CN");

        var captor = org.mockito.ArgumentCaptor.forClass(ModelConnection.class);
        verify(store).save(captor.capture());
        ModelConnection saved = captor.getValue();
        assertThat(saved.region()).isEqualTo("CN");
        assertThat(new String(saved.encryptedCredential(), StandardCharsets.UTF_8)).doesNotContain("qoder-token");

        when(store.find(eq(user), eq(ModelConnectionSource.QODER))).thenReturn(Optional.of(saved));
        assertThat(service.qoderCredential(user)).map(QoderCredential::personalAccessToken).contains("qoder-token");
    }

    @Test
    void disconnectingRemovesTheCredentialButKeepsTheRow() {
        var store = mock(ModelConnectionStore.class);
        var service = service(store);
        UUID user = UUID.randomUUID();

        service.markRevoked(user, ModelConnectionSource.QODER);

        verify(store).revoke(user, ModelConnectionSource.QODER);
    }

    @Test
    void aFailedSyncIsRecordedWithoutTouchingTheCredential() {
        var store = mock(ModelConnectionStore.class);
        var service = service(store);
        UUID user = UUID.randomUUID();

        service.markError(user, ModelConnectionSource.CODEX, "授权已失效，请重新授权");

        verify(store).markStatus(user, ModelConnectionSource.CODEX, ModelConnectionStatus.ERROR, "授权已失效，请重新授权");
    }

    @Test
    void anExpiredAccessTokenIsRefreshedBeforeItIsUsed() {
        var store = mock(ModelConnectionStore.class);
        var oauth = mock(CodexOAuthService.class);
        var service = new ModelConnectionService(store, cipher(), new tools.jackson.databind.ObjectMapper(), oauth);
        UUID user = UUID.randomUUID();
        var expired = new CodexCredential("old-access", "refresh-token", null, "Bearer",
                1_000_000_000L, List.of(), "client", "host", "account-1", "user@example.com");
        var refreshed = new CodexCredential("new-access", "new-refresh", null, "Bearer",
                4_000_000_000L, List.of(), "client", "host", "account-1", "user@example.com");

        var encrypted = cipher().encrypt(user, new tools.jackson.databind.ObjectMapper()
                .writeValueAsString(expired));
        var row = new ModelConnection(user, ModelConnectionSource.CODEX, ModelConnectionStatus.ACTIVE,
                "user@example.com", "account-1", "client", "host", "GLOBAL", List.of(),
                encrypted.ciphertext(), encrypted.iv(), null, null, null);
        when(store.findLocked(eq(user), eq(ModelConnectionSource.CODEX))).thenReturn(Optional.of(row));
        when(oauth.refresh(eq(user), any())).thenReturn(Optional.of(refreshed));

        assertThat(service.codexCredential(user)).map(CodexCredential::accessToken).contains("new-access");
        verify(store, org.mockito.Mockito.atLeastOnce()).save(any(ModelConnection.class));
    }

    @Test
    void theRotatingRefreshTokenIsExchangedUnderTheRowLock() {
        var store = mock(ModelConnectionStore.class);
        var oauth = mock(CodexOAuthService.class);
        var service = new ModelConnectionService(store, cipher(), new tools.jackson.databind.ObjectMapper(), oauth);
        UUID user = UUID.randomUUID();
        var expired = new CodexCredential("old-access", "refresh-token", null, "Bearer",
                1_000_000_000L, List.of(), "client", "host", "account-1", "user@example.com");
        var refreshed = new CodexCredential("new-access", "new-refresh", null, "Bearer",
                4_000_000_000L, List.of(), "client", "host", "account-1", "user@example.com");

        var encrypted = cipher().encrypt(user, new tools.jackson.databind.ObjectMapper()
                .writeValueAsString(expired));
        var row = new ModelConnection(user, ModelConnectionSource.CODEX, ModelConnectionStatus.ACTIVE,
                "user@example.com", "account-1", "client", "host", "GLOBAL", List.of(),
                encrypted.ciphertext(), encrypted.iv(), null, null, null);
        when(store.findLocked(eq(user), eq(ModelConnectionSource.CODEX))).thenReturn(Optional.of(row));
        when(oauth.refresh(eq(user), any())).thenReturn(Optional.of(refreshed));

        service.codexCredential(user);

        // The credential is read under a lock, so a second request waits for this exchange
        // instead of spending the same rotating refresh token.
        verify(store).findLocked(eq(user), eq(ModelConnectionSource.CODEX));
        verify(oauth, org.mockito.Mockito.times(1)).refresh(eq(user), any());
    }
}
