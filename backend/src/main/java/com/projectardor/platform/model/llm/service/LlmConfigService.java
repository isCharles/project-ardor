package com.projectardor.platform.model.llm.service;

import java.util.UUID;
import java.util.Locale;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.projectardor.platform.model.llm.domain.LlmProvider;
import com.projectardor.platform.model.llm.domain.LlmProviderConfig;
import com.projectardor.platform.model.llm.repository.LlmProviderConfigRepository;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;
import com.projectardor.platform.model.llm.web.LlmConfigResponse;
import com.projectardor.platform.model.llm.web.LlmConfigUpdateRequest;
import com.projectardor.common.security.ExternalBaseUrlPolicy;
import com.projectardor.admin.service.SystemApiConfigService;

@Service
public class LlmConfigService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LlmConfigService.class);

    private static final String LOCAL_SELECTOR = "https://ardor-local.invalid/v1";
    private static final java.util.Set<String> LOCAL_MODELS =
            java.util.Set.of("workbuddy", "codex", "qoder");

    @org.springframework.beans.factory.annotation.Value("${app.model.local-bridge-url:}")
    private String localBridgeUrl = "";

    @org.springframework.beans.factory.annotation.Value("${app.model.local-bridge-chat-models:workbuddy}")
    private java.util.Set<String> localBridgeChatModels = java.util.Set.of("workbuddy");

    @org.springframework.beans.factory.annotation.Value("${app.model.local-bridge-shared-token:}")
    private String sharedChatToken = "";

    @org.springframework.beans.factory.annotation.Value("${app.model.local-bridge-grant-key:}")
    private String localBridgeGrantKey = "";

    private final LlmProviderConfigRepository repository;
    private final ApiKeyCipher cipher;
    private final ExternalBaseUrlPolicy externalBaseUrlPolicy;
    private final SystemApiConfigService systemConfigService;

    public LlmConfigService(
            LlmProviderConfigRepository repository,
            ApiKeyCipher cipher,
            ExternalBaseUrlPolicy externalBaseUrlPolicy,
            SystemApiConfigService systemConfigService) {
        this.repository = repository;
        this.cipher = cipher;
        this.externalBaseUrlPolicy = externalBaseUrlPolicy;
        this.systemConfigService = systemConfigService;
    }

    @Transactional(readOnly = true)
    public LlmConfigResponse get(UUID userId) {
        return repository.findByUserId(userId)
                .map(LlmConfigResponse::configured)
                .orElseGet(() -> systemConfigService.view(com.projectardor.admin.domain.SystemApiServiceType.PRIMARY_LLM)
                        .map(view -> LlmConfigResponse.inherited(
                                LlmProvider.valueOf(view.provider().strip().toUpperCase(Locale.ROOT)),
                                view.baseUrl(), view.model(), view.keyHint()))
                        .orElseGet(LlmConfigResponse::unconfigured));
    }

    @Transactional(readOnly = true)
    public LlmRuntimeConfig getRuntimeConfig(UUID userId) {
        var personal = repository.findByUserId(userId);
        if (personal.isEmpty()) {
            return systemConfigService.primaryLlm()
                    .orElseThrow(() -> new IllegalStateException("管理员尚未配置 LLM，您也可以在设置中添加个人配置"));
        }
        LlmProviderConfig config = personal.get();
        String apiKey = cipher.decrypt(
                userId,
                config.getEncryptedApiKey(),
                config.getApiKeyIv());
        return new LlmRuntimeConfig(
                config.getProvider(),
                runtimeBaseUrl(config.getProvider(), config.getBaseUrl(), config.getModel()),
                config.getModel(),
                apiKey);
    }

    @Transactional(readOnly = true)
    public String apiKeyForTest(UUID userId, String suppliedApiKey) {
        String apiKey = suppliedApiKey == null ? "" : suppliedApiKey.strip();
        if (!apiKey.isBlank()) return apiKey;
        var existing = repository.findByUserId(userId);
        if (existing.isPresent()) {
            if (LOCAL_SELECTOR.equals(existing.get().getBaseUrl())) {
                throw new IllegalArgumentException("Enter a credential for this discovery endpoint");
            }
            return cipher.decrypt(userId, existing.get().getEncryptedApiKey(), existing.get().getApiKeyIv());
        }
        return systemConfigService.primaryLlm().map(LlmRuntimeConfig::apiKey)
                .orElseThrow(() -> new IllegalArgumentException("请填写 API Key 后再获取模型列表"));
    }

    @Transactional(readOnly = true)
    public LlmRuntimeConfig runtimeConfigForTest(UUID userId, LlmConfigUpdateRequest request) {
        String apiKey = request.apiKey() == null ? "" : request.apiKey().strip();
        boolean local = LOCAL_SELECTOR.equals(request.baseUrl().strip());
        if (apiKey.isBlank() && (local || repository.findByUserId(userId)
                .filter(c -> LOCAL_SELECTOR.equals(c.getBaseUrl())).isPresent())) {
            throw new IllegalArgumentException("Enter the credential for this model route");
        }
        if (apiKey.isBlank()) {
            var existing = repository.findByUserId(userId);
            if (existing.isPresent()) {
                apiKey = cipher.decrypt(userId, existing.get().getEncryptedApiKey(), existing.get().getApiKeyIv());
            } else {
                apiKey = systemConfigService.primaryLlm().map(LlmRuntimeConfig::apiKey)
                        .orElseThrow(() -> new IllegalArgumentException("请填写 API Key 后再测试连接"));
            }
        }
        return new LlmRuntimeConfig(
                request.provider(), runtimeBaseUrl(request.provider(), request.baseUrl(), request.model().strip()),
                request.model().strip(), apiKey);
    }

    @Transactional
    public LlmConfigResponse upsert(UUID userId, LlmConfigUpdateRequest request) {
        String model = request.model().strip();
        String baseUrl = LOCAL_SELECTOR.equals(request.baseUrl().strip())
                ? LOCAL_SELECTOR : normalizeBaseUrl(request.baseUrl());
        if (LOCAL_SELECTOR.equals(baseUrl)) {
            runtimeBaseUrl(request.provider(), baseUrl, model);
        }
        var existing = repository.findByUserId(userId);
        if ((request.apiKey() == null || request.apiKey().isBlank()) && existing.isPresent()
                && LOCAL_SELECTOR.equals(baseUrl) != LOCAL_SELECTOR.equals(existing.get().getBaseUrl())) {
            throw new IllegalArgumentException("Enter the credential for this model route");
        }
        LlmProviderConfig config = existing.orElseGet(() -> LlmProviderConfig.create(userId));

        if (request.apiKey() != null && !request.apiKey().isBlank()) {
            String apiKey = request.apiKey().strip();
            ApiKeyCipher.EncryptedValue encrypted = cipher.encrypt(userId, apiKey);
            config.update(
                    request.provider(), baseUrl, model,
                    encrypted.ciphertext(), encrypted.iv(), keyHint(apiKey));
        } else if (existing.isPresent()) {
            config.updateConnection(request.provider(), baseUrl, model);
        } else {
            throw new IllegalArgumentException("首次配置时必须填写 API Key");
        }

        return LlmConfigResponse.configured(repository.save(config));
    }

    @Transactional
    public void delete(UUID userId) {
        repository.deleteByUserId(userId);
    }

    public Optional<LlmRuntimeConfig> sharedChatBridge() {
        if (sharedChatToken.isBlank() || !localBridgeChatModels.contains("workbuddy")) return Optional.empty();
        String model = "workbuddy/cn/hy4flash-free";
        return Optional.of(new LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                runtimeBaseUrl(LlmProvider.OPENAI_COMPATIBLE, LOCAL_SELECTOR, model), model, sharedChatToken));
    }

    /**
     * The model bridge of this deployment. It is separate from the shared chat route because a
     * user connection needs the bridge even when no shared chat model is published.
     *
     * <p>A bridge address that fails validation is reported as no bridge at all, so a
     * misconfigured deployment still serves its own models instead of failing the whole catalog.
     */
    public Optional<LlmRuntimeConfig> localBridgeEndpoint() {
        if (localBridgeUrl.isBlank()) return Optional.empty();
        try {
            return Optional.of(new LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE, validatedBridgeUrl(), "",
                    sharedChatToken));
        } catch (IllegalStateException misconfigured) {
            log.warn("The deployment model bridge address is invalid: {}", misconfigured.getMessage());
            return Optional.empty();
        }
    }

    /** True when the deployment signed per-user bridge grants, which user connections need. */
    public boolean localBridgeGrantsEnabled() {
        return localBridgeGrantKey != null && !localBridgeGrantKey.isBlank();
    }

    public boolean isConfiguredLocalBridge(LlmRuntimeConfig config) {
        return isLocalBridge(config) && config.baseUrl().equals(localBridgeUrl);
    }

    /**
     * True when the config addresses this deployment's bridge, whatever model it carries.
     *
     * <p>The bridge endpoint has no model of its own: a user connection reaches the bridge before
     * a model is chosen, so the catalog request must not depend on a model being present.
     */
    public boolean isBridgeEndpoint(LlmRuntimeConfig config) {
        if (config == null || config.provider() != LlmProvider.OPENAI_COMPATIBLE) return false;
        if (localBridgeUrl.isBlank() || !config.baseUrl().equals(localBridgeUrl)) return false;
        String host = java.net.URI.create(config.baseUrl()).getHost();
        return "127.0.0.1".equals(host) || "host.docker.internal".equals(host);
    }
    public boolean localBridgeChatEnabled(LlmRuntimeConfig config, String model) {
        return isConfiguredLocalBridge(config)
                && localModelSource(model) != null && localBridgeChatModels.contains(localModelSource(model));
    }

    private String runtimeBaseUrl(LlmProvider provider, String raw, String model) {
        if (raw == null || !LOCAL_SELECTOR.equals(raw.strip())) return normalizeBaseUrl(raw);
        if (provider != LlmProvider.OPENAI_COMPATIBLE || localModelSource(model) == null || localBridgeUrl.isBlank()) {
            throw new IllegalArgumentException("Local model route is unavailable");
        }
        return validatedBridgeUrl();
    }

    /**
     * The configured bridge address, checked against the shape a loopback bridge must have. The
     * bridge is reached over the loopback interface, so a deployment that points it anywhere else
     * is a misconfiguration rather than a remote service.
     */
    private String validatedBridgeUrl() {
        var uri = java.net.URI.create(localBridgeUrl);
        if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 1
                || !java.util.Set.of("127.0.0.1", "host.docker.internal").contains(uri.getHost())
                || !"/v1".equals(uri.getRawPath()) || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException("Invalid deployment model bridge URL");
        }
        return localBridgeUrl;
    }

    public static boolean isLocalBridge(LlmRuntimeConfig config) {
        if (config.provider() != LlmProvider.OPENAI_COMPATIBLE || localModelSource(config.model()) == null) return false;
        String host = java.net.URI.create(config.baseUrl()).getHost();
        return "127.0.0.1".equals(host) || "host.docker.internal".equals(host);
    }

    public static String localModelSource(String model) {
        if (model == null) return null;
        if (LOCAL_MODELS.contains(model)) return model;
        int separator = model.indexOf('/');
        if (separator < 1) return null;
        String route = model.substring(0, separator);
        String modelId = model.substring(separator + 1);
        if (!LOCAL_MODELS.contains(route)) return null;
        if (route.equals("workbuddy")) {
            if (!modelId.startsWith("cn/")) return null;
            modelId = modelId.substring(3);
        }
        return modelId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") ? route : null;
    }

    private String normalizeBaseUrl(String rawBaseUrl) {
        return externalBaseUrlPolicy.normalizeAndValidate(rawBaseUrl);
    }

    private String keyHint(String apiKey) {
        int start = Math.max(0, apiKey.length() - 4);
        return "••••" + apiKey.substring(start);
    }

    public record LlmRuntimeConfig(
            LlmProvider provider,
            String baseUrl,
            String model,
            String apiKey) {
    }
}
