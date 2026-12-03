package com.projectardor.platform.model.llm.service;

import java.time.Duration;
import java.util.List;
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

    public LocalBridgeUsageService(LlmConfigService configs, ObjectMapper mapper) {
        this.configs = configs;
        this.mapper = mapper;
    }

    public Optional<SourceUsage> usage(UUID userId, String source) {
        if (!"codex".equals(source) && !"qoder".equals(source)) return Optional.empty();
        try {
            var config = configs.sharedChatBridge().orElseGet(() -> configs.getRuntimeConfig(userId));
            if (!configs.localBridgeChatEnabled(config, source)) return Optional.empty();
            String json = localClient.get().uri(config.baseUrl() + "/ardor/" + source + "-usage")
                    .headers(headers -> headers.setBearerAuth(config.apiKey()))
                    .retrieve().body(String.class);
            var result = json == null ? null : mapper.readValue(json, SourceUsage.class);
            return Optional.ofNullable(result).filter(value -> source.equals(value.source()));
        } catch (RuntimeException unavailable) {
            log.debug("Local model quota unavailable for {}: {}", source, unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public List<SourceModel> models(LlmConfigService.LlmRuntimeConfig config) {
        if (!configs.isConfiguredLocalBridge(config)) return List.of();
        try {
            String json = catalogClient.get().uri(config.baseUrl() + "/models")
                    .headers(headers -> headers.setBearerAuth(config.apiKey()))
                    .retrieve().body(String.class);
            var response = json == null ? null : mapper.readValue(json, ModelList.class);
            return response == null || response.data() == null ? List.of() : response.data();
        } catch (RuntimeException unavailable) {
            log.info("Local model catalog unavailable: {}", unavailable.getClass().getSimpleName());
            return List.of();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelList(List<SourceModel> data) {}
    public record SourceModel(String id, String name, String source, Boolean available, Double creditMultiplier, Boolean routeDefault) {}

    public record SourceUsage(String source, List<UsageWindow> windows, List<CreditBucket> creditBuckets, long observedAt) {}
    public record CreditBucket(String kind, double remaining, Double total) {}
    public record UsageWindow(double remainingPercent, int windowMinutes, Long resetsAt) {}
}
