package com.projectardor.platform.model.connection.service;

import java.util.List;

/**
 * The credential of a "Sign in with ChatGPT" connection. Stored encrypted; never returned to a
 * browser. {@code refreshToken} rotates, so it is replaced together with the access token.
 */
public record CodexCredential(
        String accessToken,
        String refreshToken,
        String idToken,
        String tokenType,
        Long expiresAtEpochSecond,
        List<String> scopes,
        String clientId,
        String hostId,
        String accountId,
        String email) {

    public CodexCredential {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    /** ChatGPT plan usage needs its own scope; an identity-only token cannot call models. */
    public boolean canUsePlan() {
        return scopes.contains("chatgpt.tokens.use.direct") || scopes.contains("resource.invoke");
    }

    public boolean expired(long nowEpochSecond) {
        return expiresAtEpochSecond != null && expiresAtEpochSecond <= nowEpochSecond;
    }
}
