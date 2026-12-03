package com.projectardor.platform.model.connection.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.projectardor.platform.model.connection.domain.ModelConnectionSource;

class ModelConnectionGrantServiceTests {

    private static final String KEY = "grant-key-that-is-long-enough-1234";

    private ModelConnectionGrantService service(String key) {
        var service = new ModelConnectionGrantService(new tools.jackson.databind.ObjectMapper());
        ReflectionTestUtils.setField(service, "grantKey", key);
        return service;
    }

    @Test
    void carriesOnlyTheCredentialsOfTheNamedUser() {
        var service = service(KEY);
        UUID user = UUID.randomUUID();
        String grant = service.issue(user, Map.of(
                ModelConnectionSource.CODEX, "codex-token",
                ModelConnectionSource.QODER, "qoder-token"));

        assertThat(service.userFor(grant)).isEqualTo(user.toString());
        assertThat(service.credentialFor(grant, ModelConnectionSource.CODEX)).isEqualTo("codex-token");
        assertThat(service.credentialFor(grant, ModelConnectionSource.QODER)).isEqualTo("qoder-token");
        // A grant never unlocks a source it does not name.
        assertThat(service.credentialFor(grant, ModelConnectionSource.CODEX)).isNotEqualTo("qoder-token");
    }

    @Test
    void rejectsAGrantSignedWithAnotherKey() {
        var issuer = service(KEY);
        var other = service("a-completely-different-key-12345");
        String grant = issuer.issue(UUID.randomUUID(), Map.of(ModelConnectionSource.CODEX, "codex-token"));

        assertThat(other.credentialFor(grant, ModelConnectionSource.CODEX)).isEmpty();
        assertThat(other.userFor(grant)).isEmpty();
    }

    @Test
    void rejectsATamperedGrant() {
        var service = service(KEY);
        String grant = service.issue(UUID.randomUUID(), Map.of(ModelConnectionSource.CODEX, "codex-token"));
        String tampered = grant.substring(0, grant.indexOf('.') + 1) + "AAAA";

        assertThat(service.credentialFor(tampered, ModelConnectionSource.CODEX)).isEmpty();
        assertThat(service.credentialFor("not-a-grant", ModelConnectionSource.CODEX)).isEmpty();
        assertThat(service.credentialFor("", ModelConnectionSource.CODEX)).isEmpty();
    }

    @Test
    void refusesToIssueWithoutAConfiguredKey() {
        var service = service("");
        assertThat(service.enabled()).isFalse();
        assertThatThrownBy(() -> service.issue(UUID.randomUUID(), Map.of(ModelConnectionSource.CODEX, "token")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void omitsSourcesWithoutACredential() {
        var service = service(KEY);
        String grant = service.issue(UUID.randomUUID(), Map.of(
                ModelConnectionSource.CODEX, "codex-token",
                ModelConnectionSource.QODER, ""));

        assertThat(service.credentialFor(grant, ModelConnectionSource.CODEX)).isEqualTo("codex-token");
        assertThat(service.credentialFor(grant, ModelConnectionSource.QODER)).isEmpty();
    }
}
