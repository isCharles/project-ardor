package com.projectardor.platform.model.connection.domain;

import java.util.Locale;

/**
 * A provider a user can connect with their own account. The wire id is what the model catalog
 * and the local bridge use to route a request, so it must stay stable across releases.
 */
public enum ModelConnectionSource {

    /** OpenAI "Sign in with ChatGPT": ChatGPT subscription models on the user's own plan. */
    CODEX("codex"),
    /** Qoder personal access token: the user's own Qoder models, multipliers and credits. */
    QODER("qoder");

    private final String id;

    ModelConnectionSource(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static ModelConnectionSource fromId(String raw) {
        if (raw == null) return null;
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        for (ModelConnectionSource source : values()) {
            if (source.id.equals(normalized) || source.name().toLowerCase(Locale.ROOT).equals(normalized)) {
                return source;
            }
        }
        return null;
    }
}
