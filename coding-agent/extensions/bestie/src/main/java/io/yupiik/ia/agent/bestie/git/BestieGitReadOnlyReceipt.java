/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Objects;

/** Controller effect debt, independent of resource cleanup and worker-local effect receipts. */
@JsonModel
public record BestieGitReadOnlyReceipt(
        int version,
        BestieGitSessionBinding.InvocationIdentity invocation,
        String session,
        String selectionFingerprint,
        String scopeUsername,
        State state) {
    public static final String KIND = "git-read-only-receipt";

    @JsonModel
    public enum State {
        PENDING,
        RESOLVED_READ_ONLY
    }

    public BestieGitReadOnlyReceipt {
        Objects.requireNonNull(invocation);
        Objects.requireNonNull(state);
        // Reuse the exact invocation identity validation, not its resource completion semantics.
        new BestieGitResourceReceipt(version, invocation, false);
        if (session == null
                || session.isBlank()
                || selectionFingerprint == null
                || selectionFingerprint.isBlank()
                || (scopeUsername != null && scopeUsername.isBlank())
                || (state == State.RESOLVED_READ_ONLY && scopeUsername == null)) {
            throw new IllegalArgumentException("Invalid Git read-only effect receipt");
        }
    }
}
