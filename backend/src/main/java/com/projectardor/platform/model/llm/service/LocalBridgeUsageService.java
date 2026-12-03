package com.projectardor.platform.model.llm.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.ObjectMapper;

@Service
public class LocalBridgeUsageService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LocalBridgeUsageService.class);

    private final LlmConfigService configs;
    private final ObjectMapper mapper;
    private final RestClient localClient = OpenAiJsonModelProtocol.localClient(Duration.ofSeconds(25)).build();
    private final RestClient catalogClient = OpenAiJsonModelProtocol.localClient(Duration.ofSeconds(40)).build();
    private final RestClient checkClient = OpenAiJsonModelProtocol.localClient(Duration.ofSeconds(90)).build();

    public LocalBridgeUsageService(LlmConfigService configs, ObjectMapper mapper) {
        this.configs = configs;
        this.mapper = mapper;
    }

    public Optional<SourceUsage> usage(UUID userId, String source) {
        return usage(userId, source, null);
    }

    /**
     * Reads the quota of one source. When a per-user grant is supplied the bridge reports the
     * quota of that user's own account, never the deployment account.
     */
    public Optional<SourceUsage> usage(UUID userId, String source, String grant) {
        if (!"codex".equals(source) && !"qoder".equals(source)) return Optional.empty();
        try {
            // A per-user grant always addresses the bridge, whether or not the deployment
            // publishes that source as a shared route.
            var config = grant != null
                    ? configs.localBridgeEndpoint().orElseGet(() -> configs.sharedChatBridge()
                            .orElseGet(() -> configs.getRuntimeConfig(userId)))
                    : configs.sharedChatBridge().orElseGet(() -> configs.getRuntimeConfig(userId));
            // A per-user grant addresses the bridge directly; without one the deployment has to
            // publish that source as a shared route.
            if (!configs.isBridgeEndpoint(config) && grant == null
                    && !configs.localBridgeChatEnabled(config, source)) return Optional.empty();
            String json = localClient.get().uri(config.baseUrl() + "/ardor/" + source + "-usage")
                    .headers(headers -> headers.setBearerAuth(grant != null ? grant : config.apiKey()))
                    .retrieve().body(String.class);
            var result = json == null ? null : mapper.readValue(json, SourceUsage.class);
            return Optional.ofNullable(result).filter(value -> source.equals(value.source()));
        } catch (RuntimeException unavailable) {
            log.debug("Local model quota unavailable for {}: {}", source, unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public List<SourceModel> models(LlmConfigService.LlmRuntimeConfig config) {
        return models(config, null);
    }

    /** Reads the model catalog. A per-user grant returns that account's models. */
    public List<SourceModel> models(LlmConfigService.LlmRuntimeConfig config, String grant) {
        // The bridge endpoint carries no model, so it is checked by address rather than by the
        // model it would carry.
        if (!configs.isBridgeEndpoint(config) && !configs.isConfiguredLocalBridge(config)) return List.of();
        try {
            String json = catalogClient.get().uri(config.baseUrl() + "/models")
                    .headers(headers -> headers.setBearerAuth(grant != null ? grant : config.apiKey()))
                    .retrieve().body(String.class);
            var response = json == null ? null : mapper.readValue(json, ModelList.class);
            return response == null || response.data() == null ? List.of() : response.data();
        } catch (RuntimeException unavailable) {
            log.info("Local model catalog unavailable: {}", unavailable.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * Asks the bridge whether each granted credential can reach its provider. This is how a
     * pasted token is confirmed before it is stored.
     */
    public Map<String, ConnectionCheck> connectionCheck(String grant) {
        var endpoint = configs.localBridgeEndpoint().orElse(null);
        if (endpoint == null || grant == null) return Map.of();
        try {
            String json = checkClient.get().uri(endpoint.baseUrl() + "/ardor/connection-check")
                    .headers(headers -> headers.setBearerAuth(grant))
                    .retrieve().body(String.class);
            var response = json == null ? null : mapper.readValue(json, ConnectionCheckResponse.class);
            return response == null || response.sources() == null ? Map.of() : response.sources();
        } catch (RuntimeException unavailable) {
            log.info("Model connection check unavailable: {}", unavailable.getClass().getSimpleName());
            return Map.of();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelList(List<SourceModel> data) {}
    public record SourceModel(String id, String name, String source, Boolean available, Double creditMultiplier, Boolean routeDefault) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConnectionCheckResponse(Map<String, ConnectionCheck> sources) {}

    /** Whether one granted credential reached its provider, and why it did not when it did not. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConnectionCheck(Boolean ok, Integer models, String reason) {}

    public record SourceUsage(String source, List<UsageWindow> windows, List<CreditBucket> creditBuckets, long observedAt) {}
    public record CreditBucket(String kind, double remaining, Double total) {}
    public record UsageWindow(double remainingPercent, int windowMinutes, Long resetsAt) {}
}
