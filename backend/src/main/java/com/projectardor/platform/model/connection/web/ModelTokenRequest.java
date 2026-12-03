package com.projectardor.platform.model.connection.web;

/** The token a user pasted for a provider that only supports token access. */
public record ModelTokenRequest(String token, String region) {
}
