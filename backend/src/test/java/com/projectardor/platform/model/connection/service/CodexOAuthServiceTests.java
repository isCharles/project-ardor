package com.projectardor.platform.model.connection.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.repository.ModelConnectionStateStore;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

class CodexOAuthServiceTests {

    private static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private CodexOAuthService service(ModelConnectionStateStore states, String clientId, String redirectUri) {
        var service = new CodexOAuthService(states, new ApiKeyCipher(KEY),
                new tools.jackson.databind.ObjectMapper(), mock(RestClient.Builder.class));
        ReflectionTestUtils.setField(service, "configuredClientId", clientId);
        ReflectionTestUtils.setField(service, "configuredRedirectUri", redirectUri);
        ReflectionTestUtils.setField(service, "agentName", "Ardor");
        return service;
    }

    private Map<String, String> parse(String url) {
        var query = URI.create(url).getRawQuery();
        Map<String, String> parameters = new java.util.LinkedHashMap<>();
        for (String part : query.split("&")) {
            int separator = part.indexOf('=');
            parameters.put(URLDecoder.decode(part.substring(0, separator), StandardCharsets.UTF_8),
                    URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8));
        }
        return parameters;
    }

    @Test
    void selfRegistersWithTheOpenSourceFlowAndALoopbackCallback() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");

        var start = service.start(UUID.randomUUID(), "session-1", "urn:uuid:host", "http://localhost:3000");

        var parameters = parse(start.authorizationUrl());
        assertThat(parameters.get("client_id")).isEqualTo(CodexOAuthService.DYNAMIC_CLIENT_ID);
        assertThat(parameters.get("agent_name_hint")).isEqualTo("Ardor");
        assertThat(parameters.get("ext_agent_host_id")).isEqualTo("urn:uuid:host");
        assertThat(parameters.get("response_type")).isEqualTo("code");
        assertThat(parameters.get("redirect_uri")).isEqualTo("http://127.0.0.1:8080/api/model-connections/codex/callback");
        assertThat(parameters.get("scope")).contains("chatgpt.tokens.use.direct", "openid", "offline_access");
        assertThat(parameters.get("resource")).isEqualTo(CodexOAuthService.RESOURCE);
        assertThat(parameters.get("code_challenge_method")).isEqualTo("S256");
        assertThat(parameters.get("code_challenge")).isNotBlank();
        assertThat(parameters.get("state")).isNotBlank();
        assertThat(parameters.get("nonce")).isNotBlank();
        assertThat(start.partnerClient()).isFalse();
    }

    @Test
    void usesTheRegisteredClientAndOmitsTheSelfRegistrationHint() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "oaiapp_fixture", "https://ardor.example/api/model-connections/codex/callback");

        var start = service.start(UUID.randomUUID(), "session-1", "urn:uuid:host", "https://ardor.example");

        var parameters = parse(start.authorizationUrl());
        assertThat(parameters.get("client_id")).isEqualTo("oaiapp_fixture");
        assertThat(parameters).doesNotContainKey("agent_name_hint");
        assertThat(parameters.get("redirect_uri")).isEqualTo("https://ardor.example/api/model-connections/codex/callback");
        assertThat(start.partnerClient()).isTrue();
    }

    @Test
    void storesTheTransactionHashedAndBoundToTheSession() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");
        UUID user = UUID.randomUUID();

        service.start(user, "session-1", "urn:uuid:host", "http://localhost:3000");

        var hash = org.mockito.ArgumentCaptor.forClass(String.class);
        var sessionHash = org.mockito.ArgumentCaptor.forClass(String.class);
        var appOrigin = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(states).insert(hash.capture(), eq(user), eq(ModelConnectionSource.CODEX),
                sessionHash.capture(), any(), any(), anyString(), anyString(), appOrigin.capture(),
                any(), any(), any(Instant.class));
        // Neither the state nor the session id is stored in the clear.
        assertThat(hash.getValue()).hasSize(64).isNotEqualTo("session-1");
        assertThat(sessionHash.getValue()).hasSize(64).isNotEqualTo("session-1");
        assertThat(appOrigin.getValue()).isEqualTo("http://localhost:3000");
    }

    @Test
    void aRegisteredClientAlwaysExchangesWithItsOwnClientId() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "oaiapp_fixture", "https://ardor.example/api/model-connections/codex/callback");

        // A callback may carry any client id; a deployment with a registered client ignores it.
        assertThat(service.resolveClientId("oaiapp_someone_else", "oaiapp_pending"))
                .isEqualTo("oaiapp_fixture");
    }

    @Test
    void aSelfRegisteringClientUsesTheIdTheCallbackReturned() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");

        assertThat(service.resolveClientId("oaiapp_issued", null)).isEqualTo("oaiapp_issued");
        assertThat(service.resolveClientId(null, "oaiapp_pending")).isEqualTo("oaiapp_pending");
        assertThat(service.resolveClientId(null, null)).isBlank();
    }

    @Test
    void aReplayedCallbackIsRejectedBecauseTheTransactionIsConsumedOnce() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");
        when(states.consume(anyString(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.complete(null, "session-1", "state-value", "code", "oaiapp_x", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("失效");
    }

    @Test
    void aCallbackWithoutACodeIsRejected() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");

        assertThatThrownBy(() -> service.complete(null, "session-1", "state-value", null, "oaiapp_x", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("授权码");
    }

    @Test
    void aCallbackFromAnotherSessionIsRejected() {
        var states = mock(ModelConnectionStateStore.class);
        var service = service(states, "", "http://127.0.0.1:8080/api/model-connections/codex/callback");
        when(states.consume(anyString(), any())).thenReturn(Optional.of(
                new ModelConnectionStateStore.PendingAuthorization(UUID.randomUUID(), ModelConnectionSource.CODEX,
                        "other-session-hash", new byte[] {1}, new byte[] {2}, "nonce",
                        "http://127.0.0.1:8080/api/model-connections/codex/callback", "", "oaiapp_x", "host")));

        assertThatThrownBy(() -> service.complete(null, "session-1", "state-value", "code", "oaiapp_x", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("会话");
    }
}
