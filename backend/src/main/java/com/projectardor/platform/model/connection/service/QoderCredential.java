package com.projectardor.platform.model.connection.service;

/**
 * The credential of a Qoder connection. Qoder has no third-party OAuth, so the officially
 * supported machine-to-machine path is a personal access token created by the user.
 */
public record QoderCredential(String personalAccessToken, String region) {

    public String effectiveRegion() {
        return region == null || region.isBlank() ? "GLOBAL" : region;
    }
}
