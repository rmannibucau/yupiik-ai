/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Objects;

/** Independent, non-content controller-resource debt. Worker exit cannot settle it. */
@JsonModel
public record BestieGitResourceReceipt(
        int version, BestieGitSessionBinding.InvocationIdentity invocation, boolean drained) {
    public static final String KIND = "git-resource-receipt";

    public BestieGitResourceReceipt {
        Objects.requireNonNull(invocation);
        if (version != 1
                || invocation.run() == null
                || invocation.run().isBlank()
                || invocation.attempt() == null
                || invocation.attempt().isBlank()
                || invocation.generation() <= 0
                || invocation.pid() <= 0
                || invocation.boot() == null
                || invocation.boot().isBlank()
                || invocation.processStart() == null
                || invocation.processStart().isBlank()) {
            throw new IllegalArgumentException("Invalid Git resource identity");
        }
    }
}
