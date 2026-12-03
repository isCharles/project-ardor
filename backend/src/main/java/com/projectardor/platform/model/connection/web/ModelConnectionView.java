package com.projectardor.platform.model.connection.web;

/**
 * What the settings page shows about one provider connection. It never carries a credential;
 * only the account label the provider returned.
 */
public record ModelConnectionView(
        String source,
        String status,
        String accountLabel,
        String region,
        boolean connected,
        boolean planUsage,
        String lastError,
        Long credentialExpiresAt) {

    public static ModelConnectionView notConnected(String source) {
        return new ModelConnectionView(source, "NONE", null, "GLOBAL", false, false, null, null);
    }
}
