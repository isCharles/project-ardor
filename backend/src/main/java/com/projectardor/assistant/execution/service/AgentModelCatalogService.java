package com.projectardor.assistant.execution.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.projectardor.assistant.ReasoningDepth;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.service.ModelConnectionGrantService;
import com.projectardor.platform.model.connection.service.ModelConnectionService;
import com.projectardor.platform.model.integrations.domain.AuxiliaryServiceType;
import com.projectardor.platform.model.integrations.service.AuxiliaryApiConfigService;
import com.projectardor.platform.model.llm.domain.LlmProvider;
import com.projectardor.platform.model.llm.service.LlmConfigService;
import com.projectardor.platform.model.llm.service.LlmModelDiscoveryService;
import com.projectardor.platform.model.llm.service.LocalBridgeUsageService;

/**
 * Resolves the user-selectable chat models. The primary model comes from the existing LLM
 * settings; the relay/fallback integration contributes every model ID it advertises, so the
 * composer can expose the same catalog users see in their relay dashboard.
 *
 * <p>Secrets never leave this service. A selected relay model reuses only that integration's
 * provider/base URL/key; the model ID is the only client-controlled part.</p>
 */
@Service
public class AgentModelCatalogService {

    private static final Logger log = LoggerFactory.getLogger(AgentModelCatalogService.class);

    public static final String PRIMARY = "PRIMARY";
    public static final String FALLBACK = "FALLBACK";
    public static final String FALLBACK_PREFIX = "FALLBACK:";
    private static final String CONFIGURED_PRIMARY = "CONFIGURED_PRIMARY";
    private static final String LOCAL_PREFIX = "LOCAL:";
    private static final String FREE_WORKBUDDY_MODEL = "workbuddy/cn/hy4flash-free";
    // https://learn.chatgpt.com/docs/pricing#token-rates (Standard purchased-credit rate).
    private static final Map<String, TokenRate> CODEX_CREDIT_RATES = Map.ofEntries(
            Map.entry("codex/gpt-6.2-astra", new TokenRate(200, 10, 1000)),
            Map.entry("codex/gpt-6.2-sol", new TokenRate(50, 2.5, 250)),
            Map.entry("codex/gpt-6.1-sol", new TokenRate(50, 2.5, 250)),
            Map.entry("codex/gpt-6.1-terra", new TokenRate(25, 1.25, 125)),
            Map.entry("codex/gpt-6-astra", new TokenRate(250, 25, 1250)),
            Map.entry("codex/gpt-6-sol", new TokenRate(50, 5, 250)),
            Map.entry("codex/gpt-6-luna", new TokenRate(2.5, 0.25, 12.5)),
            Map.entry("codex/gpt-5.6-luna", new TokenRate(5, 0.5, 30)),
            Map.entry("codex/gpt-5.6-sol", new TokenRate(100, 10, 500)),
            Map.entry("codex/gpt-5.6-terra", new TokenRate(50, 5, 300)));
    private static final int MAX_RELAY_MODELS = 300;
    private static final int MAX_CATALOG_CACHE_ENTRIES = 256;
    private static final long CATALOG_CACHE_TTL_MILLIS = 60_000;
    private static final long DESCRIPTION_REFRESH_COOLDOWN_MILLIS = 60_000;
    private static final int CATALOG_LOCK_STRIPES = 64;

    private static final Set<String> THINKING_EFFORTS = Set.of("AUTO", "QUICK", "STANDARD", "DEEP");
    private static final long MIN_CONTEXT_WINDOW = 32_768;
    private static final long MAX_CONTEXT_WINDOW = 10_000_000;

    private final LlmConfigService llmConfigService;
    private final AuxiliaryApiConfigService auxiliaryConfigService;
    private final LlmModelDiscoveryService modelDiscoveryService;
    private final UserModelSettingsStore settingsStore;
    private final LocalBridgeUsageService localBridge;
    private final ModelConnectionService connections;
    private final ModelConnectionGrantService grants;
    private final ConcurrentHashMap<UUID, CatalogEntry> catalogCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RelaySnapshot> relaySnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> descriptionRefreshAt = new ConcurrentHashMap<>();
    private final Object[] catalogLocks = createLockStripes(CATALOG_LOCK_STRIPES);

    /** Kept for direct unit construction; production uses the Spring constructor below. */
    public AgentModelCatalogService(LlmConfigService llmConfigService,
            AuxiliaryApiConfigService auxiliaryConfigService,
            LlmModelDiscoveryService modelDiscoveryService) {
        this(llmConfigService, auxiliaryConfigService, modelDiscoveryService, null);
    }

    public AgentModelCatalogService(LlmConfigService llmConfigService,
            AuxiliaryApiConfigService auxiliaryConfigService,
            LlmModelDiscoveryService modelDiscoveryService,
            UserModelSettingsStore settingsStore) {
        this(llmConfigService, auxiliaryConfigService, modelDiscoveryService, settingsStore, null);
    }

    public AgentModelCatalogService(LlmConfigService llmConfigService,
            AuxiliaryApiConfigService auxiliaryConfigService,
            LlmModelDiscoveryService modelDiscoveryService,
            UserModelSettingsStore settingsStore,
            LocalBridgeUsageService localBridge) {
        this(llmConfigService, auxiliaryConfigService, modelDiscoveryService, settingsStore, localBridge, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentModelCatalogService(LlmConfigService llmConfigService,
            AuxiliaryApiConfigService auxiliaryConfigService,
            LlmModelDiscoveryService modelDiscoveryService,
            UserModelSettingsStore settingsStore,
            LocalBridgeUsageService localBridge,
            ModelConnectionService connections,
            ModelConnectionGrantService grants) {
        this.llmConfigService = llmConfigService;
        this.auxiliaryConfigService = auxiliaryConfigService;
        this.modelDiscoveryService = modelDiscoveryService;
        this.settingsStore = settingsStore;
        this.localBridge = localBridge;
        this.connections = connections;
        this.grants = grants;
    }

    public List<Option> options(UUID userId) {
        CatalogEntry existing = catalogCache.get(userId);
        if (isFresh(existing)) return existing.options();
        synchronized (catalogLocks[Math.floorMod(userId.hashCode(), catalogLocks.length)]) {
            existing = catalogCache.get(userId);
            if (isFresh(existing)) return existing.options();
            if (catalogCache.size() >= MAX_CATALOG_CACHE_ENTRIES) catalogCache.clear();
            List<Option> options = loadOptions(userId);
            catalogCache.put(userId, new CatalogEntry(options, System.currentTimeMillis()));
            return options;
        }
    }

    public String descriptionFingerprint(UUID userId, String label) {
        String normalized = label == null ? "" : label.strip();
        Option option = findAvailableOption(userId, normalized).orElseGet(() -> {
            refreshCatalogForDescription(userId);
            return findAvailableOption(userId, normalized)
                    .orElseThrow(() -> new IllegalArgumentException("未知的模型选项"));
        });
        return descriptionFingerprint(resolve(userId, option.id()).config());
    }

    private void refreshCatalogForDescription(UUID userId) {
        Object lock = catalogLocks[Math.floorMod(userId.hashCode(), catalogLocks.length)];
        synchronized (lock) {
            long now = System.currentTimeMillis();
            Long last = descriptionRefreshAt.get(userId);
            if (last != null && now - last < DESCRIPTION_REFRESH_COOLDOWN_MILLIS) return;
            if (descriptionRefreshAt.size() >= MAX_CATALOG_CACHE_ENTRIES) descriptionRefreshAt.clear();
            descriptionRefreshAt.put(userId, now);
            catalogCache.remove(userId);
        }
    }

    private Optional<Option> findAvailableOption(UUID userId, String label) {
        return options(userId).stream()
                .filter(candidate -> candidate.available() && candidate.label().equals(label))
                .findFirst();
    }

    private static boolean isFresh(CatalogEntry entry) {
        return entry != null && entry.createdAt() + CATALOG_CACHE_TTL_MILLIS > System.currentTimeMillis();
    }

    private static Object[] createLockStripes(int size) {
        Object[] locks = new Object[size];
        Arrays.setAll(locks, ignored -> new Object());
        return locks;
    }

    private static String descriptionFingerprint(LlmConfigService.LlmRuntimeConfig config) {
        return ModelConfigFingerprint.of(config);
    }

    private Map<String, UserModelSettingsStore.Setting> settingsFor(UUID userId) {
        if (settingsStore == null) return Map.of();
        try {
            return settingsStore.findAll(userId);
        } catch (RuntimeException unavailable) {
            log.warn("User model settings unavailable: {}", unavailable.getClass().getSimpleName());
            return Map.of();
        }
    }

    private List<Option> loadOptions(UUID userId) {
        Map<String, UserModelSettingsStore.Setting> settings = settingsFor(userId);
        List<Option> options = new ArrayList<>();
        String grant = grantFor(userId);
        List<LocalBridgeUsageService.SourceModel> bridgeModels = bridgeModels(userId, grant);
        try {
            var primary = chatPrimary(userId);
            if (LlmConfigService.isLocalBridge(primary)) {
                appendLocalModels(options, userId, primary, settings, bridgeModels, grant);
            } else {
                options.add(option(PRIMARY, primary, settings));
                appendConnectionModels(options, userId, settings, bridgeModels, grant);
            }
            if (llmConfigService.sharedChatBridge().isPresent()) {
                appendConfiguredPrimary(options, userId, settings);
            }
        } catch (RuntimeException unavailable) {
            options.add(new Option(PRIMARY, "Primary model", "OPENAI_COMPATIBLE", false, false,
                    ModelReasoningPolicy.levels(new LlmConfigService.LlmRuntimeConfig(
                            LlmProvider.OPENAI_COMPATIBLE, "https://example.invalid", "unknown", "redacted"))));
        }
        auxiliaryConfigService.runtimeConfig(userId, AuxiliaryServiceType.FALLBACK_LLM)
                .ifPresentOrElse(fallback -> options.addAll(relayOptions(userId, fallback, settings)),
                        () -> options.add(new Option(FALLBACK, "Fallback model", "OPENAI_COMPATIBLE", false, false,
                                ModelReasoningPolicy.levels(new LlmConfigService.LlmRuntimeConfig(
                                        LlmProvider.OPENAI_COMPATIBLE, "https://example.invalid", "unknown", "redacted")))));
        return List.copyOf(options);
    }

    /**
     * Builds the signed grant that lets the bridge act for this user. It carries only that
     * user's own provider credentials, so one account can never spend another account's quota.
     */
    private String grantFor(UUID userId) {
        if (connections == null || grants == null || !grants.enabled()) return null;
        Map<ModelConnectionSource, String> credentials = new LinkedHashMap<>();
        connections.codexCredential(userId)
                .ifPresent(credential -> credentials.put(ModelConnectionSource.CODEX, credential.accessToken()));
        connections.qoderCredential(userId)
                .ifPresent(credential -> credentials.put(ModelConnectionSource.QODER, credential.personalAccessToken()));
        if (credentials.isEmpty()) return null;
        return grants.issue(userId, credentials);
    }

    private List<LocalBridgeUsageService.SourceModel> bridgeModels(UUID userId, String grant) {
        if (localBridge == null) return List.of();
        return llmConfigService.localBridgeEndpoint()
                .map(endpoint -> localBridge.models(endpoint, grant))
                .orElse(List.of());
    }

    private LlmConfigService.LlmRuntimeConfig chatPrimary(UUID userId) {
        return llmConfigService.sharedChatBridge().orElseGet(() -> llmConfigService.getRuntimeConfig(userId));
    }

    private void appendConfiguredPrimary(List<Option> options, UUID userId,
            Map<String, UserModelSettingsStore.Setting> settings) {
        try {
            var configured = llmConfigService.getRuntimeConfig(userId);
            if (!LlmConfigService.isLocalBridge(configured)) {
                options.add(option(CONFIGURED_PRIMARY, configured, settings));
            }
        } catch (RuntimeException unavailable) {
            log.debug("Configured primary chat model unavailable: {}", unavailable.getClass().getSimpleName());
        }
    }

    private void appendLocalModels(List<Option> options, UUID userId, LlmConfigService.LlmRuntimeConfig primary,
            Map<String, UserModelSettingsStore.Setting> settings,
            List<LocalBridgeUsageService.SourceModel> models, String grant) {
        Set<String> seen = new LinkedHashSet<>();
        String selectedId = "workbuddy".equals(primary.model()) ? FREE_WORKBUDDY_MODEL : primary.model();
        var primaryModel = models.stream().filter(model -> model != null && (selectedId.equals(model.id())
                || (Boolean.TRUE.equals(model.routeDefault()) && selectedId.equals(model.source())))).findFirst().orElse(null);
        if (primaryModel != null) {
            seen.add(primaryModel.id());
            options.add(option(PRIMARY, primary, settings, primaryModel.name(),
                    Boolean.TRUE.equals(primaryModel.available()), primaryModel.creditMultiplier(), primaryModel.id()));
        } else if (selectedId.contains("/")) {
            seen.add(selectedId);
            options.add(option(PRIMARY, primary, settings));
        }
        for (var model : models) {
            if (model == null || model.id() == null || model.source() == null
                    || !model.id().startsWith(model.source() + "/")
                    || !model.source().equals(LlmConfigService.localModelSource(model.id()))
                    || !seen.add(model.id())) continue;
            options.add(option(LOCAL_PREFIX + model.id(), modelConfig(userId, primary, model.id(), grant), settings,
                    model.name(), Boolean.TRUE.equals(model.available()), model.creditMultiplier(), model.id(),
                    userOwned(model, userId)));
        }
    }

    /** True when the model belongs to a connection this user owns. */
    private boolean userOwned(LocalBridgeUsageService.SourceModel model, UUID userId) {
        return model != null && model.source() != null && connectedSources(userId).contains(model.source());
    }

    /** Lists the models of the user's own connections when the chat route is not the bridge. */
    private void appendConnectionModels(List<Option> options, UUID userId,
            Map<String, UserModelSettingsStore.Setting> settings,
            List<LocalBridgeUsageService.SourceModel> models, String grant) {
        Set<String> connected = connectedSources(userId);
        if (connected.isEmpty() || grant == null) return;
        Set<String> seen = new LinkedHashSet<>();
        for (var model : models) {
            if (model == null || model.id() == null || model.source() == null
                    || !connected.contains(model.source())
                    || !model.id().startsWith(model.source() + "/")
                    || !seen.add(model.id())) continue;
            options.add(option(LOCAL_PREFIX + model.id(), modelConfig(userId, null, model.id(), grant), settings,
                    model.name(), Boolean.TRUE.equals(model.available()), model.creditMultiplier(), model.id(), true));
        }
    }

    /** The sources this user has an active connection for. */
    private Set<String> connectedSources(UUID userId) {
        if (connections == null) return Set.of();
        Set<String> connected = new LinkedHashSet<>();
        for (ModelConnectionSource source : ModelConnectionSource.values()) {
            connections.connection(userId, source)
                    .filter(connection -> connection.usable())
                    .ifPresent(connection -> connected.add(source.id()));
        }
        return connected;
    }

    /**
     * The runtime configuration of one listed model. A model of the user's own connection is
     * reached through the bridge with that user's grant, so the request spends that user's
     * quota and not the deployment's.
     */
    private LlmConfigService.LlmRuntimeConfig modelConfig(UUID userId, LlmConfigService.LlmRuntimeConfig primary,
            String modelId, String grant) {
        String source = LlmConfigService.localModelSource(modelId);
        if (grant != null && source != null && connectedSources(userId).contains(source)) {
            var endpoint = llmConfigService.localBridgeEndpoint().orElse(null);
            if (endpoint != null) {
                return new LlmConfigService.LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                        endpoint.baseUrl(), modelId, grant);
            }
        }
        return primary == null
                ? new LlmConfigService.LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                        "https://example.invalid", modelId, "unknown")
                : localConfig(primary, modelId);
    }

    public List<Option> updateSettings(UUID userId, List<SettingsUpdate> updates) {
        if (settingsStore == null) throw new IllegalStateException("模型设置暂不可用");
        if (updates == null || updates.isEmpty()) throw new IllegalArgumentException("没有需要保存的模型设置");
        if (updates.size() > MAX_RELAY_MODELS) throw new IllegalArgumentException("一次保存的模型过多");
        List<SettingsUpdate> validated = updates.stream().map(this::validated).toList();
        List<Prepared> prepared = validated.stream().map(update -> {
            var config = resolve(userId, update.modelChoice()).config();
            return new Prepared(update, config);
        }).toList();
        for (Prepared item : prepared) {
            var update = item.update();
            var config = item.config();
            settingsStore.save(userId, ModelConfigFingerprint.of(config), config.provider().name(),
                    Optional.ofNullable(config.baseUrl()).orElse(""), Optional.ofNullable(config.model()).orElse(""),
                    update.visible() == null || update.visible(), update.thinkingEffort(),
                    update.contextWindowTokens());
        }
        catalogCache.remove(userId);
        return options(userId);
    }

    private SettingsUpdate validated(SettingsUpdate update) {
        if (update == null) throw new IllegalArgumentException("没有需要保存的模型设置");
        String effort = update.thinkingEffort() == null || update.thinkingEffort().isBlank()
                ? "AUTO" : update.thinkingEffort().strip().toUpperCase(Locale.ROOT);
        if (!THINKING_EFFORTS.contains(effort)) throw new IllegalArgumentException("无效的思考力度");
        Long window = update.contextWindowTokens();
        if (window != null && (window < MIN_CONTEXT_WINDOW || window > MAX_CONTEXT_WINDOW))
            throw new IllegalArgumentException("上下文窗口需在 32K 到 10M 之间");
        return new SettingsUpdate(update.modelChoice(), update.visible(), effort, window);
    }

    public record SettingsUpdate(String modelChoice, Boolean visible, String thinkingEffort,
            Long contextWindowTokens) {}

    public Resolved resolve(UUID userId, String choice) {
        String normalized = choice == null ? PRIMARY : choice.strip().toUpperCase(Locale.ROOT);
        if (normalized.startsWith(LOCAL_PREFIX)) {
            var primary = chatPrimary(userId);
            String model = choice.strip().substring(LOCAL_PREFIX.length());
            if (!model.contains("/")) model = model.toLowerCase(Locale.ROOT);
            String optionId = LOCAL_PREFIX + model;
            // The model has to be in this user's own catalog. A model id alone never grants access.
            boolean allowed = !model.contains("/") || options(userId).stream()
                    .anyMatch(option -> option.available() && option.id().equals(optionId));
            if (!allowed) {
                throw new IllegalArgumentException("该模型不在你当前连接的可用目录中");
            }
            String source = LlmConfigService.localModelSource(model);
            if (source != null && connectedSources(userId).contains(source)) {
                String grant = grantFor(userId);
                if (grant != null) {
                    return new Resolved(optionId, modelConfig(userId, primary, model, grant));
                }
            }
            if (!llmConfigService.localBridgeChatEnabled(primary, model)) {
                throw new IllegalArgumentException("本机聊天模型尚未启用");
            }
            return new Resolved(optionId, localConfig(primary, model));
        }
        if (normalized.startsWith(FALLBACK_PREFIX)) {
            var fallback = auxiliaryConfigService.runtimeConfig(userId, AuxiliaryServiceType.FALLBACK_LLM)
                    .orElseThrow(() -> new IllegalArgumentException("备用模型尚未配置"));
            String model = choice.strip().substring(FALLBACK_PREFIX.length()).strip();
            if (model.isBlank()) throw new IllegalArgumentException("未知的模型选项");
            return new Resolved(FALLBACK, relayConfig(fallback, model));
        }
        if (FALLBACK.equals(normalized)) {
            var fallback = auxiliaryConfigService.runtimeConfig(userId, AuxiliaryServiceType.FALLBACK_LLM)
                    .orElseThrow(() -> new IllegalArgumentException("备用模型尚未配置"));
            return new Resolved(FALLBACK, fallback(fallback));
        }
        if (CONFIGURED_PRIMARY.equals(normalized) && llmConfigService.sharedChatBridge().isPresent()) {
            var configured = llmConfigService.getRuntimeConfig(userId);
            if (!LlmConfigService.isLocalBridge(configured)) return new Resolved(CONFIGURED_PRIMARY, configured);
        }
        if (!PRIMARY.equals(normalized)) throw new IllegalArgumentException("未知的模型选项");
        var primary = chatPrimary(userId);
        if (LlmConfigService.isLocalBridge(primary) && !llmConfigService.localBridgeChatEnabled(primary, primary.model())) {
            throw new IllegalArgumentException("本机聊天模型尚未启用");
        }
        return new Resolved(PRIMARY, primary);
    }

    private static LlmConfigService.LlmRuntimeConfig localConfig(
            LlmConfigService.LlmRuntimeConfig primary, String model) {
        return new LlmConfigService.LlmRuntimeConfig(
                primary.provider(), primary.baseUrl(), model, primary.apiKey());
    }

    public boolean nativeControl(UUID userId, String choice) {
        return ModelReasoningPolicy.resolve(resolve(userId, choice).config(), ReasoningDepth.AUTO).nativeControl();
    }

    private List<Option> relayOptions(UUID userId, AuxiliaryApiConfigService.AuxiliaryRuntimeConfig raw,
            Map<String, UserModelSettingsStore.Setting> settings) {
        List<String> models = relayModels(userId, raw);
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (raw.model() != null && !raw.model().isBlank()) unique.add(raw.model());
        for (String model : models) {
            if (model != null && !model.isBlank()) unique.add(model);
            if (unique.size() >= MAX_RELAY_MODELS) break;
        }
        return unique.stream().map(model -> {
            var config = relayConfig(raw, model);
            return option(FALLBACK_PREFIX + model, config, settings);
        }).toList();
    }

    private List<String> relayModels(UUID userId, AuxiliaryApiConfigService.AuxiliaryRuntimeConfig raw) {
        LlmProvider configured = provider(raw.provider());
        String baseUrl = normalizedBaseUrl(raw.baseUrl());
        LinkedHashSet<String> found = new LinkedHashSet<>();
        // A relay can split its catalog: Claude on the Anthropic endpoint, GPT/Seed/etc.
        // on the OpenAI-compatible /v1 endpoint, and occasionally a broader root list.
        if (configured == LlmProvider.ANTHROPIC_COMPATIBLE) {
            try {
                found.addAll(modelDiscoveryService.list(LlmProvider.OPENAI_COMPATIBLE,
                        openAiBase(raw.baseUrl()), raw.apiKey()));
            } catch (RuntimeException openAiDiscoveryFailure) {
                log.info("Relay OpenAI model discovery unavailable: provider={}, host={}, failure={}",
                        configured, host(raw.baseUrl()), openAiDiscoveryFailure.getClass().getSimpleName());
            }
            try {
                found.addAll(modelDiscoveryService.list(LlmProvider.OPENAI_COMPATIBLE,
                        raw.baseUrl(), raw.apiKey()));
            } catch (RuntimeException rootDiscoveryFailure) {
                log.info("Relay root model discovery unavailable: host={}, failure={}",
                        host(raw.baseUrl()), rootDiscoveryFailure.getClass().getSimpleName());
            }
        }
        try {
            found.addAll(modelDiscoveryService.list(configured, raw.baseUrl(), raw.apiKey()));
        } catch (RuntimeException configuredDiscoveryFailure) {
            log.info("Relay model discovery unavailable: provider={}, host={}, failure={}",
                    configured, host(raw.baseUrl()), configuredDiscoveryFailure.getClass().getSimpleName());
        }
        if (found.isEmpty()) {
            RelaySnapshot snapshot = relaySnapshots.get(userId);
            if (snapshot != null && snapshot.matches(configured.name(), baseUrl)) {
                // Relay discovery is a best-effort probe; a transient failure must not hide models
                // the user could still call successfully.
                log.info("Using last-known relay models: provider={}, host={}, count={}",
                        configured, host(baseUrl), snapshot.models().size());
                found.addAll(snapshot.models());
            }
        } else {
            if (relaySnapshots.size() >= MAX_CATALOG_CACHE_ENTRIES) relaySnapshots.clear();
            relaySnapshots.put(userId, new RelaySnapshot(configured.name(), baseUrl, List.copyOf(found)));
        }
        if (found.isEmpty() && raw.model() != null && !raw.model().isBlank()) found.add(raw.model());
        return new ArrayList<>(found);
    }

    private static String normalizedBaseUrl(String baseUrl) {
        return Optional.ofNullable(baseUrl).orElse("").replaceAll("/+$", "");
    }

    private record RelaySnapshot(String provider, String baseUrl, List<String> models) {
        boolean matches(String provider, String baseUrl) {
            return this.provider.equals(provider) && this.baseUrl.equals(baseUrl);
        }
    }

    private LlmConfigService.LlmRuntimeConfig relayConfig(
            AuxiliaryApiConfigService.AuxiliaryRuntimeConfig raw, String model) {
        String selected = model == null || model.isBlank() ? raw.model() : model;
        if (provider(raw.provider()) == LlmProvider.ANTHROPIC_COMPATIBLE && !isAnthropicModel(selected)) {
            return new LlmConfigService.LlmRuntimeConfig(LlmProvider.OPENAI_COMPATIBLE,
                    openAiBase(raw.baseUrl()), selected, raw.apiKey());
        }
        return new LlmConfigService.LlmRuntimeConfig(provider(raw.provider()), raw.baseUrl(), selected, raw.apiKey());
    }

    private static String openAiBase(String baseUrl) {
        String normalized = Optional.ofNullable(baseUrl).orElse("").replaceAll("/+$", "");
        return normalized.endsWith("/v1") ? normalized : normalized + "/v1";
    }

    private static String host(String baseUrl) {
        try {
            return java.net.URI.create(Optional.ofNullable(baseUrl).orElse("")).getHost();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static boolean isAnthropicModel(String model) {
        String normalized = Optional.ofNullable(model).orElse("").toLowerCase(Locale.ROOT);
        return normalized.contains("claude") || normalized.contains("opus")
                || normalized.contains("sonnet") || normalized.contains("haiku");
    }

    private Option option(String id, LlmConfigService.LlmRuntimeConfig config,
            Map<String, UserModelSettingsStore.Setting> settings) {
        return option(id, config, settings, null, true, null, config.model(), false);
    }

    private Option option(String id, LlmConfigService.LlmRuntimeConfig config,
            Map<String, UserModelSettingsStore.Setting> settings, String discoveredName, boolean available, Double creditMultiplier, String modelId) {
        return option(id, config, settings, discoveredName, available, creditMultiplier, modelId, false);
    }

    /**
     * @param userOwned the model belongs to the user's own provider connection, so the deployment
     *     does not have to publish that source for the user to reach it.
     */
    private Option option(String id, LlmConfigService.LlmRuntimeConfig config,
            Map<String, UserModelSettingsStore.Setting> settings, String discoveredName, boolean available,
            Double creditMultiplier, String modelId, boolean userOwned) {
        String settingsKey = ModelConfigFingerprint.of(config);
        UserModelSettingsStore.Setting setting = settings.get(settingsKey);
        boolean local = LlmConfigService.isLocalBridge(config);
        String source = local ? LlmConfigService.localModelSource(config.model())
                : id.startsWith(FALLBACK) ? "relay" : "primary";
        String label = discoveredName;
        if (label == null || label.isBlank()) {
            label = isFreeWorkbuddy(config.model()) ? "WorkBuddy HY4 Flash Free" : config.model();
        }
        boolean reachable = available && (userOwned || !local
                || llmConfigService.localBridgeChatEnabled(config, config.model()));
        return new Option(id, label, config.provider().name(),
                reachable,
                !local && ModelReasoningPolicy.resolve(config, ReasoningDepth.AUTO).nativeControl(),
                ModelReasoningPolicy.levels(config), AgentImageModelPolicy.supports(config),
                setting == null || setting.visible(),
                setting == null ? "AUTO" : setting.thinkingEffort(),
                setting == null ? null : setting.contextWindowTokens(),
                settingsKey, local, source, creditMultiplier,
                "codex".equals(source) ? CODEX_CREDIT_RATES.get(modelId) : null,
                isFreeWorkbuddy(config.model()),
                connectionLabel(source, config.baseUrl()));
    }

    /**
     * The name of the connection a model belongs to. An API key of the OpenAI platform is not a
     * ChatGPT subscription, so the two never share a name.
     */
    private static String connectionLabel(String source, String baseUrl) {
        if ("codex".equals(source)) return "Codex";
        if ("qoder".equals(source)) return "Qoder";
        if ("workbuddy".equals(source)) return "WorkBuddy";
        String host = host(baseUrl);
        if (host.endsWith("openai.com")) return "OpenAI API";
        if (host.endsWith("deepseek.com")) return "DeepSeek";
        if (host.endsWith("anthropic.com")) return "Anthropic";
        if (host.endsWith("qoder.com")) return "Qoder";
        if (host.endsWith("workbuddy.cn")) return "WorkBuddy";
        return "relay".equals(source) ? "Relay" : "Primary connection";
    }

    private static boolean isFreeWorkbuddy(String model) {
        return "workbuddy".equals(model) || FREE_WORKBUDDY_MODEL.equals(model);
    }

    private LlmConfigService.LlmRuntimeConfig fallback(AuxiliaryApiConfigService.AuxiliaryRuntimeConfig config) {
        return new LlmConfigService.LlmRuntimeConfig(provider(config.provider()), config.baseUrl(),
                config.model(), config.apiKey());
    }

    private static LlmProvider provider(String raw) {
        String normalized = Optional.ofNullable(raw).orElse("").strip().toUpperCase(Locale.ROOT);
        return normalized.contains("ANTHROPIC") ? LlmProvider.ANTHROPIC_COMPATIBLE : LlmProvider.OPENAI_COMPATIBLE;
    }

    public record TokenRate(double input, double cachedInput, double output) {}

    public record Option(String id, String label, String provider, boolean available, boolean nativeControl,
            List<ModelReasoningPolicy.Level> reasoningLevels, boolean imageInput, boolean visible,
            String thinkingEffort, Long contextWindowTokens, String settingsKey, boolean textOnly, String source, Double creditMultiplier, TokenRate tokenRate, boolean free, String sourceLabel) {
        public Option(String id, String label, String provider, boolean available, boolean nativeControl,
                List<ModelReasoningPolicy.Level> reasoningLevels) {
            this(id, label, provider, available, nativeControl, reasoningLevels, false, true, "AUTO", null, null, false, id.startsWith(FALLBACK) ? "relay" : "primary", null, null, false, null);
        }

        public Option(String id, String label, String provider, boolean available, boolean nativeControl,
                List<ModelReasoningPolicy.Level> reasoningLevels, boolean imageInput) {
            this(id, label, provider, available, nativeControl, reasoningLevels, imageInput, true, "AUTO", null, null, false, id.startsWith(FALLBACK) ? "relay" : "primary", null, null, false, null);
        }
    }

    public record Resolved(String id, LlmConfigService.LlmRuntimeConfig config) {
    }

    private record CatalogEntry(List<Option> options, long createdAt) {}
    private record Prepared(SettingsUpdate update, LlmConfigService.LlmRuntimeConfig config) {}
}
