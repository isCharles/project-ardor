package com.projectardor.platform.model.connection.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

import com.projectardor.platform.model.connection.domain.ModelConnectionSource;
import com.projectardor.platform.model.connection.repository.ModelConnectionStateStore;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;

import tools.jackson.databind.ObjectMapper;

/**
 * "Sign in with ChatGPT" for one Ardor user.
 *
 * <p>Two client classes exist. A commercial partner registers an {@code oaiapp_} client id and
 * an exact HTTPS callback, which is what a public deployment needs. The open-source flow
 * registers itself on first use with {@code dynamic_agent_client} and a loopback callback, which
 * only reaches the server when the browser and the server share a machine, so it fits the
 * self-hosted deployment mode. Both use the same authorization code flow with PKCE and an
 * OpenID Connect identity token.</p>
 */
@Service
public class CodexOAuthService {

    static final String ISSUER = "https://auth.openai.com";
    static final String AUTHORIZE_PATH = "/api/accounts/authorize";
    static final String TOKEN_PATH = "/api/accounts/oauth/token";
    static final String JWKS_PATH = "/.well-known/jwks.json";
    static final String RESOURCE = "https://api.openai.com/v1";
    static final String DYNAMIC_CLIENT_ID = "dynamic_agent_client";
    public static final String PLAN_SCOPE = "chatgpt.tokens.use.direct";
    static final String DEFAULT_SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct";
    static final Duration TRANSACTION_TTL = Duration.ofMinutes(10);

    private final ModelConnectionStateStore states;
    private final ApiKeyCipher cipher;
    private final ObjectMapper mapper;
    private final RestClient http;
    private final SecureRandom random = new SecureRandom();

    @Value("${app.model.openai.client-id:}")
    private String configuredClientId = "";

    @Value("${app.model.openai.client-secret:}")
    private String configuredClientSecret = "";

    @Value("${app.model.openai.redirect-uri:}")
    private String configuredRedirectUri = "";

    @Value("${app.model.openai.scopes:" + DEFAULT_SCOPES + "}")
    private String scopes = DEFAULT_SCOPES;

    @Value("${app.model.openai.agent-name:Ardor}")
    private String agentName = "Ardor";

    public CodexOAuthService(ModelConnectionStateStore states, ApiKeyCipher cipher, ObjectMapper mapper,
            RestClient.Builder clients) {
        this.states = states;
        this.cipher = cipher;
        this.mapper = mapper;
        this.http = clients.build();
    }

    /** True when the deployment registered a client id, which is the mode a public web app needs. */
    public boolean partnerClientConfigured() {
        return configuredClientId != null && !configuredClientId.isBlank();
    }

    public String redirectUri() {
        return configuredRedirectUri == null || configuredRedirectUri.isBlank()
                ? "http://127.0.0.1:8080/api/model-connections/codex/callback"
                : configuredRedirectUri.strip();
    }

    /**
     * Creates a one-time authorization transaction and returns the vendor URL to open. The state
     * is stored hashed and bound to the browser session that started the flow.
     */
    @Transactional
    public AuthorizationStart start(UUID userId, String sessionId, String hostId, String appOrigin) {
        states.deleteExpired(Instant.now());
        String state = randomToken(32);
        String nonce = randomToken(32);
        String verifier = randomToken(64);
        String challenge = base64Url(sha256(verifier.getBytes(StandardCharsets.UTF_8)));
        String redirectUri = redirectUri();
        ApiKeyCipher.EncryptedValue encrypted = cipher.encrypt(userId, verifier);

        states.insert(stateHash(state), userId, ModelConnectionSource.CODEX, sessionHash(sessionId),
                encrypted.ciphertext(), encrypted.iv(), nonce, redirectUri, appOrigin, null, hostId,
                Instant.now().plus(TRANSACTION_TTL));

        Map<String, String> parameters = new LinkedHashMap<>();
        if (partnerClientConfigured()) {
            parameters.put("client_id", configuredClientId.strip());
        } else {
            parameters.put("client_id", DYNAMIC_CLIENT_ID);
            parameters.put("agent_name_hint", agentName);
        }
        parameters.put("ext_agent_host_id", hostId);
        parameters.put("response_type", "code");
        parameters.put("redirect_uri", redirectUri);
        parameters.put("scope", scopes);
        parameters.put("resource", RESOURCE);
        parameters.put("state", state);
        parameters.put("nonce", nonce);
        parameters.put("code_challenge_method", "S256");
        parameters.put("code_challenge", challenge);
        return new AuthorizationStart(ISSUER + AUTHORIZE_PATH + "?" + encode(parameters),
                partnerClientConfigured(), redirectUri);
    }

    /**
     * Completes the authorization. The transaction is consumed before the code is exchanged, so a
     * replayed callback cannot obtain a second credential.
     *
     * <p>The user is taken from the consumed transaction. When the callback arrives on the same
     * session that started the flow, {@code expectedUserId} must match it as well.</p>
     */
    @Transactional
    public Completion complete(UUID expectedUserId, String sessionId, String state, String code,
            String issuedClientId, String error) {
        if (state == null || state.isBlank()) {
            throw new IllegalArgumentException("回调缺少授权码");
        }
        // A malformed callback does not burn the transaction, so the user can still finish it.
        if ((error == null || error.isBlank()) && (code == null || code.isBlank())) {
            throw new IllegalArgumentException("回调缺少授权码");
        }
        var pending = states.consume(stateHash(state), Instant.now())
                .orElseThrow(() -> new IllegalArgumentException("连接已失效，请重新发起"));
        if (error != null && !error.isBlank()) {
            throw new IllegalArgumentException("连接未完成：" + error);
        }
        if (expectedUserId != null && !pending.userId().equals(expectedUserId)) {
            throw new IllegalArgumentException("连接已失效，请重新发起");
        }
        if (sessionId != null && !sessionId.isBlank() && !pending.sessionHash().equals(sessionHash(sessionId))) {
            throw new IllegalArgumentException("回调与发起连接的会话不一致");
        }
        // Only a self-registering client learns its client id from the callback. A deployment
        // with a registered client always uses that one, so a callback cannot pick another.
        String clientId = resolveClientId(issuedClientId, pending.issuedClientId());
        if (clientId == null || clientId.isBlank() || DYNAMIC_CLIENT_ID.equals(clientId)) {
            throw new IllegalArgumentException("供应商未返回可用的客户端标识，请重新授权");
        }
        String verifier = cipher.decrypt(pending.userId(), pending.codeVerifier(), pending.codeVerifierIv());
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", clientId);
        form.put("code", code);
        form.put("code_verifier", verifier);
        form.put("redirect_uri", pending.redirectUri());
        form.put("resource", RESOURCE);
        TokenResponse response = exchange(form);
        return new Completion(pending.userId(),
                toCredential(response, clientId, pending.hostId(), pending.nonce()), pending.appOrigin());
    }

    /**
     * Refreshes the access token when it expired. Refresh tokens rotate, so the whole credential
     * is replaced together and the previous refresh token is discarded.
     */
    @Transactional
    public Optional<CodexCredential> refresh(UUID userId, CodexCredential current) {
        if (current == null || current.refreshToken() == null || current.refreshToken().isBlank()) {
            return Optional.empty();
        }
        String clientId = current.clientId() != null && !current.clientId().isBlank()
                ? current.clientId() : configuredClientId.strip();
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("client_id", clientId);
        form.put("refresh_token", current.refreshToken());
        form.put("resource", RESOURCE);
        try {
            TokenResponse response = exchange(form);
            return Optional.of(toCredential(response, clientId, current.hostId(), null));
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    /**
     * Picks the client id to exchange the code with. A deployment with a registered client
     * always uses that one, so a callback cannot make Ardor exchange the code with another
     * client. A self-registering client learns its id from the callback.
     */
    String resolveClientId(String issuedClientId, String pendingClientId) {
        if (partnerClientConfigured()) return configuredClientId.strip();
        if (issuedClientId != null && !issuedClientId.isBlank()) return issuedClientId.strip();
        return pendingClientId != null && !pendingClientId.isBlank() ? pendingClientId : configuredClientId.strip();
    }

    private TokenResponse exchange(Map<String, String> form) {
        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        form.forEach(body::add);
        try {
            var request = http.post().uri(ISSUER + TOKEN_PATH)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .accept(MediaType.APPLICATION_JSON);
            if (partnerClientConfigured() && configuredClientSecret != null && !configuredClientSecret.isBlank()) {
                String basic = Base64.getEncoder().encodeToString(
                        (configuredClientId.strip() + ":" + configuredClientSecret.strip())
                                .getBytes(StandardCharsets.UTF_8));
                request.header("Authorization", "Basic " + basic);
            }
            String json = request.body(body).retrieve().body(String.class);
            return TokenResponse.parse(mapper, json);
        } catch (RestClientResponseException failure) {
            throw new IllegalArgumentException("供应商拒绝了授权码，请重新连接");
        }
    }

    private CodexCredential toCredential(TokenResponse response, String clientId, String hostId, String nonce) {
        if (response.accessToken() == null || response.accessToken().isBlank()) {
            throw new IllegalArgumentException("供应商没有返回访问令牌");
        }
        JWTClaimsSet claims = verifyIdentity(response.idToken(), clientId, nonce);
        String accountId = claims.getSubject();
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("供应商返回的身份信息不完整");
        }
        Object emailClaim = claims.getClaim("email");
        String email = emailClaim instanceof String value ? value : null;
        return new CodexCredential(response.accessToken(), response.refreshToken(), response.idToken(),
                response.tokenType() == null ? "Bearer" : response.tokenType(),
                response.expiresIn() == null ? null : Instant.now().getEpochSecond() + response.expiresIn(),
                response.scopes(), clientId, hostId, accountId, email);
    }

    /**
     * Verifies the identity token against the provider's published keys. The audience is the
     * client id issued for this user, which for a self-registered client is only known after the
     * callback returns it.
     */
    private JWTClaimsSet verifyIdentity(String idToken, String clientId, String nonce) {
        if (idToken == null || idToken.isBlank()) {
            throw new IllegalArgumentException("供应商没有返回身份令牌");
        }
        try {
            String jwks = http.get().uri(ISSUER + JWKS_PATH).retrieve().body(String.class);
            JWKSource<SecurityContext> keys = new ImmutableJWKSet<>(
                    JWKSet.parse(jwks == null ? "{}" : jwks));
            ConfigurableJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(
                    JWSAlgorithm.RS256, (selector, context) -> keys.get(selector, context)));
            JWTClaimsSet claims = processor.process(idToken, null);
            if (!ISSUER.equals(claims.getIssuer())) {
                throw new IllegalArgumentException("身份令牌的签发方不正确");
            }
            if (claims.getAudience() == null || !claims.getAudience().contains(clientId)) {
                throw new IllegalArgumentException("身份令牌的受众不正确");
            }
            Date expiration = claims.getExpirationTime();
            if (expiration == null || expiration.before(new Date())) {
                throw new IllegalArgumentException("身份令牌已过期");
            }
            if (nonce != null && !nonce.isBlank() && !nonce.equals(claims.getStringClaim("nonce"))) {
                throw new IllegalArgumentException("身份令牌的随机数不匹配");
            }
            return claims;
        } catch (IllegalArgumentException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("无法验证供应商的身份令牌");
        }
    }

    private static String stateHash(String state) {
        return hex(sha256(state.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sessionHash(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? "" : hex(sha256(sessionId.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }

    private static String base64Url(byte[] input) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(input);
    }

    private static String hex(byte[] input) {
        StringBuilder builder = new StringBuilder(input.length * 2);
        for (byte value : input) builder.append(String.format("%02x", value));
        return builder.toString();
    }

    private String randomToken(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return base64Url(buffer);
    }

    private static String encode(Map<String, String> parameters) {
        StringBuilder builder = new StringBuilder();
        parameters.forEach((key, value) -> {
            if (value == null) return;
            if (builder.length() > 0) builder.append('&');
            builder.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return builder.toString();
    }

    /** The page the user came from, so a failed callback can still return to the app. */
    public String appOriginOf(String state) {
        if (state == null || state.isBlank()) return "";
        return states.peekAppOrigin(stateHash(state)).orElse("");
    }

    /** Where the user should be sent to approve the connection. */
    public record AuthorizationStart(String authorizationUrl, boolean partnerClient, String redirectUri) {
    }
    /** The completed connection. The user id comes from the consumed transaction. */
    public record Completion(UUID userId, CodexCredential credential, String appOrigin) {
    }

    /** The token endpoint response. */
    record TokenResponse(String accessToken, String refreshToken, String idToken, String tokenType,
            Long expiresIn, List<String> scopes) {

        static TokenResponse parse(ObjectMapper mapper, String json) {
            if (json == null || json.isBlank()) {
                throw new IllegalArgumentException("供应商没有返回令牌");
            }
            var root = mapper.readTree(json);
            String scope = root.path("scope").asText("");
            List<String> scopes = new ArrayList<>();
            for (String part : scope.strip().split("\\s+")) {
                if (!part.isBlank()) scopes.add(part);
            }
            Long expiresIn = root.has("expires_in") ? root.get("expires_in").asLong() : null;
            return new TokenResponse(
                    root.path("access_token").asText(null),
                    root.path("refresh_token").asText(null),
                    root.path("id_token").asText(null),
                    root.path("token_type").asText(null),
                    expiresIn,
                    scopes);
        }
    }
}
