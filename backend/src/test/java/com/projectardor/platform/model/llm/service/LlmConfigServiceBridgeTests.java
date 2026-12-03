package com.projectardor.platform.model.llm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.projectardor.admin.service.SystemApiConfigService;
import com.projectardor.common.security.ExternalBaseUrlPolicy;
import com.projectardor.platform.model.llm.domain.LlmProvider;
import com.projectardor.platform.model.llm.repository.LlmProviderConfigRepository;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

/**
 * The bridge endpoint carries no model of its own, because a user connection reaches the bridge
 * before a model is chosen. Its validation therefore cannot depend on a model being present.
 */
class LlmConfigServiceBridgeTests {

    private final LlmProviderConfigRepository repository = mock(LlmProviderConfigRepository.class);
    private final SystemApiConfigService systemConfigService = mock(SystemApiConfigService.class);
    private final ApiKeyCipher cipher = new ApiKeyCipher("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");

    private LlmConfigService service(String bridgeUrl) {
        var service = new LlmConfigService(repository, cipher, new ExternalBaseUrlPolicy(false), systemConfigService);
        ReflectionTestUtils.setField(service, "localBridgeUrl", bridgeUrl);
        ReflectionTestUtils.setField(service, "sharedChatToken", "bridge-token");
        return service;
    }

    @Test
    void theBridgeEndpointIsAcceptedWithoutAModel() {
        var service = service("http://127.0.0.1:18769/v1");

        var endpoint = service.localBridgeEndpoint();

        assertThat(endpoint).isPresent();
        assertThat(endpoint.get().model()).isEmpty();
        assertThat(service.isBridgeEndpoint(endpoint.get())).isTrue();
    }

    @Test
    void theBridgeEndpointIsAcceptedOnTheDockerHostAlias() {
        var service = service("http://host.docker.internal:18769/v1");

        var endpoint = service.localBridgeEndpoint();

        assertThat(endpoint).isPresent();
        assertThat(service.isBridgeEndpoint(endpoint.get())).isTrue();
    }

    @Test
    void anAddressThatIsNotTheDeploymentBridgeIsRejected() {
        var service = service("http://127.0.0.1:18769/v1");
        var elsewhere = new LlmConfigService.LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                "http://127.0.0.1:19999/v1", "", "token");

        assertThat(service.isBridgeEndpoint(elsewhere)).isFalse();
    }

    @Test
    void aBridgeAddressThatIsNotOnTheLoopbackInterfaceIsRefused() {
        var service = service("http://bridge.example.com/v1");

        assertThat(service.localBridgeEndpoint()).isEmpty();
    }

    @Test
    void aBridgeAddressWithoutTheVersionPathIsRefused() {
        var service = service("http://127.0.0.1:18769/");

        assertThat(service.localBridgeEndpoint()).isEmpty();
    }

    @Test
    void noBridgeIsReportedWhenNoneIsConfigured() {
        var service = service("");

        assertThat(service.localBridgeEndpoint()).isEmpty();
        assertThat(service.isBridgeEndpoint(new LlmConfigService.LlmRuntimeConfig(
                LlmProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:18769/v1", "", "token"))).isFalse();
    }

    @Test
    void theSharedChatRouteIsStillRecognisedByItsModel() {
        var service = service("http://127.0.0.1:18769/v1");
        ReflectionTestUtils.setField(service, "localBridgeChatModels", java.util.Set.of("workbuddy"));

        var shared = service.sharedChatBridge();

        assertThat(shared).isPresent();
        assertThat(service.isConfiguredLocalBridge(shared.get())).isTrue();
    }

    @Test
    void aUserIdIsNotNeededToReachTheBridge() {
        var service = service("http://127.0.0.1:18769/v1");

        assertThat(service.localBridgeEndpoint()).map(LlmConfigService.LlmRuntimeConfig::baseUrl)
                .contains("http://127.0.0.1:18769/v1");
        assertThat(UUID.randomUUID()).isNotNull();
    }
}
