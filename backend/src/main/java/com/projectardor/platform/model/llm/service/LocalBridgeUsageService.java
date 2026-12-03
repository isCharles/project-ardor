package com.projectardor.platform.model.llm.service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

@Service
public class LocalBridgeUsageService {

    private final LlmConfigService configs;
    private final RestClient localClient = OpenAiJsonModelProtocol.localClient(Duration.ofSeconds(15)).build();

    public LocalBridgeUsageService(LlmConfigService configs) {
        this.configs = configs;
    }

    public Optional<SourceUsage> codexUsage(UUID userId) {
        try {
            var config = configs.getRuntimeConfig(userId);
            if (!configs.localBridgeChatEnabled(config, "codex")) return Optional.empty();
            var result = localClient.get().uri(config.baseUrl() + "/ardor/codex-usage")
                    .headers(headers -> headers.setBearerAuth(config.apiKey()))
                    .retrieve().body(SourceUsage.class);
            return Optional.ofNullable(result).filter(value -> "codex".equals(value.source()));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    public record SourceUsage(String source, List<UsageWindow> windows, long observedAt) {}
    public record UsageWindow(double remainingPercent, int windowMinutes, Long resetsAt) {}
}
