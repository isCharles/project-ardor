package com.projectardor.platform.model.llm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.projectardor.admin.service.SystemApiConfigService;
import com.projectardor.common.security.ExternalBaseUrlPolicy;
import com.projectardor.platform.model.llm.domain.LlmProvider;
import com.projectardor.platform.model.llm.repository.LlmProviderConfigRepository;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

/**
 * The catalog of a user's own connections is read through the bridge endpoint, which carries no
 * model. The request has to reach the bridge, otherwise a connected account sees no models.
 */
class LocalBridgeUsageServiceTests {

    private com.sun.net.httpserver.HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>("");
    private final AtomicReference<String> lastPath = new AtomicReference<>("");

    @BeforeEach
    void startServer() throws Exception {
        server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = ("""
                    {"object":"list","data":[{"id":"codex/gpt-6.2-sol","name":"GPT-6.2 Sol",
                     "source":"codex","available":true,"creditMultiplier":null,"routeDefault":true}]}
                    """).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private LlmConfigService configs(String bridgeUrl) {
        var service = new LlmConfigService(mock(LlmProviderConfigRepository.class),
                new ApiKeyCipher("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="),
                new ExternalBaseUrlPolicy(false), mock(SystemApiConfigService.class));
        ReflectionTestUtils.setField(service, "localBridgeUrl", bridgeUrl);
        ReflectionTestUtils.setField(service, "sharedChatToken", "deployment-token");
        return service;
    }

    @Test
    void readsTheCatalogThroughTheBridgeEndpointThatCarriesNoModel() {
        var configs = configs(baseUrl);
        var usage = new LocalBridgeUsageService(configs, new tools.jackson.databind.ObjectMapper());

        var endpoint = configs.localBridgeEndpoint().orElseThrow();
        var models = usage.models(endpoint, null);

        assertThat(models).extracting(LocalBridgeUsageService.SourceModel::id)
                .containsExactly("codex/gpt-6.2-sol");
        assertThat(lastPath.get()).isEqualTo("/v1/models");
    }

    @Test
    void sendsTheUsersGrantInsteadOfTheDeploymentToken() {
        var configs = configs(baseUrl);
        var usage = new LocalBridgeUsageService(configs, new tools.jackson.databind.ObjectMapper());

        var endpoint = configs.localBridgeEndpoint().orElseThrow();
        usage.models(endpoint, "grant-for-this-user");

        assertThat(lastAuthorization.get()).isEqualTo("Bearer grant-for-this-user");
    }

    @Test
    void anAddressThatIsNotTheDeploymentBridgeIsNotRead() {
        var configs = configs("http://127.0.0.1:19999/v1");
        var usage = new LocalBridgeUsageService(configs, new tools.jackson.databind.ObjectMapper());

        var elsewhere = new LlmConfigService.LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                baseUrl, "", "token");

        assertThat(usage.models(elsewhere, null)).isEmpty();
        assertThat(lastPath.get()).isEmpty();
    }

    @Test
    void theCatalogIsEmptyWhenTheBridgeDoesNotAnswer() {
        var configs = configs("http://127.0.0.1:1/v1");
        var usage = new LocalBridgeUsageService(configs, new tools.jackson.databind.ObjectMapper());

        var endpoint = configs.localBridgeEndpoint().orElseThrow();

        assertThat(usage.models(endpoint, null)).isEmpty();
    }

    @Test
    void listsTheModelsOfTheConnectedAccountOnly() {
        var configs = configs(baseUrl);
        var usage = new LocalBridgeUsageService(configs, new tools.jackson.databind.ObjectMapper());

        var endpoint = configs.localBridgeEndpoint().orElseThrow();
        List<LocalBridgeUsageService.SourceModel> models = usage.models(endpoint, "grant");

        assertThat(models).allSatisfy(model ->
                assertThat(model.source()).isEqualTo("codex"));
    }
}
