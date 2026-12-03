package com.projectardor.platform.model.connection.web;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.projectardor.platform.identity.auth.security.ArdorPrincipal;
import com.projectardor.platform.model.connection.domain.ModelConnection;
import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.domain.ModelConnectionStatus;
import com.projectardor.platform.model.connection.service.CodexOAuthService;
import com.projectardor.platform.model.connection.service.ModelConnectionGrantService;
import com.projectardor.platform.model.connection.service.ModelConnectionService;
import com.projectardor.platform.model.connection.service.QoderCredential;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;
import com.projectardor.platform.model.llm.service.LocalBridgeUsageService;

/**
 * The user's own provider connections. Every endpoint works on the calling user's connection
 * only; one account can neither see nor spend another account's quota.
 */
@RestController
@RequestMapping("/api/model-connections")
public class ModelConnectionController {

    private final ModelConnectionService connections;
    private final CodexOAuthService codexOauth;
    private final ModelConnectionGrantService grants;
    private final LocalBridgeUsageService bridge;
    private final ApiKeyCipher cipher;

    public ModelConnectionController(ModelConnectionService connections, CodexOAuthService codexOauth,
            ModelConnectionGrantService grants, LocalBridgeUsageService bridge, ApiKeyCipher cipher) {
        this.connections = connections;
        this.codexOauth = codexOauth;
        this.grants = grants;
        this.bridge = bridge;
        this.cipher = cipher;
    }

    @GetMapping
    public List<ModelConnectionView> list(@AuthenticationPrincipal ArdorPrincipal principal) {
        return views(principal.userId());
    }

    /**
     * Starts a Codex connection. The browser is sent to the provider, the user approves there
     * and the provider sends the browser back to the callback.
     */
    @PostMapping("/codex/start")
    public AuthorizationResponse startCodex(@AuthenticationPrincipal ArdorPrincipal principal,
            jakarta.servlet.http.HttpServletRequest request) {
        var start = codexOauth.start(principal.userId(), sessionId(request), cipher.stableHostId(),
                appOrigin(request));
        return new AuthorizationResponse(start.authorizationUrl(), start.partnerClient(),
                start.redirectUri(), "在供应商页面确认后即可完成连接");
    }

    /**
     * Qoder has no third-party authorization flow, so the officially supported machine access is
     * a personal access token the user creates in their own account.
     */
    @PostMapping("/qoder")
    public ModelConnectionView connectQoder(@AuthenticationPrincipal ArdorPrincipal principal,
            @RequestBody ModelTokenRequest body) {
        String token = body == null || body.token() == null ? "" : body.token().strip();
        if (token.isBlank()) {
            throw new IllegalArgumentException("请填写 Qoder 个人访问令牌");
        }
        String region = body.region() == null || body.region().isBlank() ? "GLOBAL" : body.region().strip();
        if (!"GLOBAL".equals(region) && !"CN".equals(region)) {
            throw new IllegalArgumentException("不支持的 Qoder 区域");
        }
        QoderCredential credential = new QoderCredential(token, region);
        if (!grants.enabled()) {
            throw new IllegalStateException("模型桥接授权未配置，无法校验该令牌");
        }
        var check = bridge.connectionCheck(grants.issue(principal.userId(),
                Map.of(ModelConnectionSource.QODER, token)));
        var qoderCheck = check.get(ModelConnectionSource.QODER.id());
        if (qoderCheck == null) {
            throw new IllegalStateException("模型桥接不可用，暂时无法校验该令牌");
        }
        if (!Boolean.TRUE.equals(qoderCheck.ok())) {
            throw new IllegalArgumentException(reason(qoderCheck.reason()));
        }
        connections.storeQoder(principal.userId(), credential, "Qoder " + region);
        connections.markSynced(principal.userId(), ModelConnectionSource.QODER);
        return view(principal.userId(), ModelConnectionSource.QODER);
    }

    @DeleteMapping("/{source}")
    public ModelConnectionView disconnect(@AuthenticationPrincipal ArdorPrincipal principal,
            @PathVariable String source) {
        ModelConnectionSource resolved = ModelConnectionSource.fromId(source);
        if (resolved == null) throw new IllegalArgumentException("未知的连接来源");
        connections.markRevoked(principal.userId(), resolved);
        return view(principal.userId(), resolved);
    }

    /** Re-reads the model catalog and the quota of an existing connection. */
    @PostMapping("/{source}/sync")
    public ModelConnectionView sync(@AuthenticationPrincipal ArdorPrincipal principal,
            @PathVariable String source) {
        ModelConnectionSource resolved = ModelConnectionSource.fromId(source);
        if (resolved == null) throw new IllegalArgumentException("未知的连接来源");
        var connection = connections.connection(principal.userId(), resolved).orElse(null);
        if (connection == null || !connection.hasCredential()) {
            return view(principal.userId(), resolved);
        }
        Map<ModelConnectionSource, String> credentials = new java.util.LinkedHashMap<>();
        if (resolved == ModelConnectionSource.CODEX) {
            connections.codexCredential(principal.userId())
                    .ifPresent(credential -> credentials.put(resolved, credential.accessToken()));
        } else {
            connections.qoderCredential(principal.userId())
                    .ifPresent(credential -> credentials.put(resolved, credential.personalAccessToken()));
        }
        if (credentials.isEmpty()) {
            connections.markError(principal.userId(), resolved, "授权已失效，请重新连接");
            return view(principal.userId(), resolved);
        }
        var check = bridge.connectionCheck(grants.issue(principal.userId(), credentials));
        var result = check.get(resolved.id());
        if (result == null) {
            connections.markError(principal.userId(), resolved, "模型桥接不可用，暂时无法同步");
        } else if (!Boolean.TRUE.equals(result.ok())) {
            connections.markError(principal.userId(), resolved, reason(result.reason()));
        } else {
            connections.markSynced(principal.userId(), resolved);
        }
        return view(principal.userId(), resolved);
    }

    /**
     * The provider sends the browser here after the user approved the connection. The one-time
     * state identifies the user, so the callback also works when the browser reaches the server
     * on a different host than the one that started the flow.
     */
    @GetMapping("/codex/callback")
    public void codexCallback(jakarta.servlet.http.HttpServletRequest request,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        String state = request.getParameter("state");
        String code = request.getParameter("code");
        String issuedClientId = request.getParameter("client_id");
        String error = request.getParameter("error");
        String origin = codexOauth.appOriginOf(state);
        try {
            var completion = codexOauth.complete(null, sessionId(request), state, code, issuedClientId, error);
            UUID userId = completion.userId();
            connections.storeCodex(userId, completion.credential(), accountLabel(completion.credential()));
            connections.markSynced(userId, ModelConnectionSource.CODEX);
            redirect(response, completion.appOrigin(), origin, "codex", "connected");
        } catch (RuntimeException failure) {
            redirect(response, origin, origin, "codex", "failed");
        }
    }

    private static String accountLabel(com.projectardor.platform.model.connection.service.CodexCredential credential) {
        if (credential.email() != null && !credential.email().isBlank()) return credential.email();
        return "ChatGPT";
    }

    private static void redirect(jakarta.servlet.http.HttpServletResponse response, String preferredOrigin,
            String fallbackOrigin, String source, String status) throws java.io.IOException {
        String origin = preferredOrigin != null && !preferredOrigin.isBlank() ? preferredOrigin : fallbackOrigin;
        String target = origin != null && !origin.isBlank()
                ? origin + "/app?modelConnection=" + source + "&status=" + status
                : "/app?modelConnection=" + source + "&status=" + status;
        response.sendRedirect(target);
    }

    private List<ModelConnectionView> views(UUID userId) {
        return java.util.Arrays.stream(ModelConnectionSource.values())
                .map(source -> view(userId, source))
                .toList();
    }

    private ModelConnectionView view(UUID userId, ModelConnectionSource source) {
        Optional<ModelConnection> connection = connections.connection(userId, source);
        if (connection.isEmpty() || connection.get().status() == ModelConnectionStatus.REVOKED) {
            return ModelConnectionView.notConnected(source.id());
        }
        ModelConnection current = connection.get();
        boolean planUsage = current.scopes().contains(CodexOAuthService.PLAN_SCOPE);
        return new ModelConnectionView(source.id(), current.status().name(), current.accountLabel(),
                current.region(), current.usable(), planUsage, current.lastError(),
                current.credentialExpiresAt() == null ? null : current.credentialExpiresAt().toEpochMilli());
    }

    private static String reason(String code) {
        if (code == null || code.isBlank()) return "供应商拒绝了该凭据";
        return switch (code) {
            case "qoder_auth_required", "codex_auth_required" -> "供应商拒绝了该凭据，请重新创建";
            case "qoder_quota_exhausted", "codex_quota_exhausted" -> "该账号的额度已用尽";
            case "qoder_network_unverified", "qoder_user_image_missing" -> "模型桥接未完成 Qoder 隔离配置";
            default -> "供应商拒绝了该凭据（" + code + "）";
        };
    }

    private static String sessionId(jakarta.servlet.http.HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : session.getId();
    }

    private static String appOrigin(jakarta.servlet.http.HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) return "";
        return origin.strip();
    }

    public record AuthorizationResponse(String authorizationUrl, boolean partnerClient, String redirectUri,
            String message) {
    }
}
