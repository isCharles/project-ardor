package com.projectardor.platform.model.connection.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.projectardor.platform.model.connection.domain.ModelConnectionSource;

import tools.jackson.databind.ObjectMapper;

/**
 * Issues the short-lived, signed grant that lets the local model bridge act on behalf of one
 * user. The grant carries that user's own provider credential, so the bridge can call the
 * provider as the user without the bridge ever storing a credential.
 *
 * <p>The grant is signed with a key the backend and the bridge share. It is accepted only when
 * the signature matches, the user id is present and the grant has not expired, and it is scoped
 * to the sources it names.</p>
 */
@Service
public class ModelConnectionGrantService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final long GRANT_TTL_SECONDS = 300;

    private final ObjectMapper mapper;

    @Value("${app.model.local-bridge-grant-key:}")
    private String grantKey = "";

    public ModelConnectionGrantService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public boolean enabled() {
        return grantKey != null && !grantKey.isBlank();
    }

    /**
     * Builds a grant for the given user. Each source maps to the credential the bridge must use
     * for that source; a source without a credential is left out and the bridge rejects it.
     */
    public String issue(UUID userId, Map<ModelConnectionSource, String> credentials) {
        if (!enabled()) {
            throw new IllegalStateException("模型桥接授权未配置");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("u", userId.toString());
        payload.put("x", Instant.now().getEpochSecond() + GRANT_TTL_SECONDS);
        Map<String, Object> creds = new LinkedHashMap<>();
        credentials.forEach((source, credential) -> {
            if (credential != null && !credential.isBlank()) creds.put(source.id(), credential);
        });
        payload.put("c", creds);
        String body = base64Url(mapper.writeValueAsBytes(payload));
        return body + "." + base64Url(sign(body));
    }

    /** The credential the bridge needs for one source, or empty when the grant does not carry it. */
    public String credentialFor(String grant, ModelConnectionSource source) {
        if (grant == null || grant.isBlank()) return "";
        int separator = grant.indexOf('.');
        if (separator <= 0) return "";
        String body = grant.substring(0, separator);
        byte[] expected = sign(body);
        byte[] actual = decode(grant.substring(separator + 1));
        if (actual == null || !MessageDigest.isEqual(expected, actual)) return "";
        try {
            var root = mapper.readTree(new String(decode(body), StandardCharsets.UTF_8));
            long expiry = root.path("x").asLong(0);
            if (expiry <= Instant.now().getEpochSecond()) return "";
            var creds = root.path("c");
            return creds.path(source.id()).asText("");
        } catch (RuntimeException unreadable) {
            return "";
        }
    }

    /** The user a grant was issued for, or empty when the grant is not valid. */
    public String userFor(String grant) {
        if (grant == null || grant.isBlank()) return "";
        int separator = grant.indexOf('.');
        if (separator <= 0) return "";
        String body = grant.substring(0, separator);
        if (!MessageDigest.isEqual(sign(body), decode(grant.substring(separator + 1)))) return "";
        try {
            var root = mapper.readTree(new String(decode(body), StandardCharsets.UTF_8));
            if (root.path("x").asLong(0) <= Instant.now().getEpochSecond()) return "";
            return root.path("u").asText("");
        } catch (RuntimeException unreadable) {
            return "";
        }
    }

    private byte[] sign(String body) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(grantKey.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) {
            throw new IllegalStateException("无法签名模型桥接授权", failure);
        }
    }

    private static String base64Url(byte[] input) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(input);
    }

    private static byte[] decode(String input) {
        try {
            return Base64.getUrlDecoder().decode(input);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
