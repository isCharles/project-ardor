package com.projectardor.platform.model.connection.domain;

/** Lifecycle of one user's connection to a provider. */
public enum ModelConnectionStatus {

    /** A connection was started but the user has not completed the vendor authorization yet. */
    PENDING,
    /** The credential is present and usable. */
    ACTIVE,
    /** The credential is present but the last sync or call failed; {@code lastError} explains why. */
    ERROR,
    /** The user disconnected. The credential is removed and the row keeps only the audit trail. */
    REVOKED
}
