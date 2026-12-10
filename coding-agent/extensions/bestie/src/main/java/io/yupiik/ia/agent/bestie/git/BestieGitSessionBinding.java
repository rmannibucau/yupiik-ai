/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskTranscriptPurge;

/** Non-content creation receipt, not a credential or a historical session adoption mechanism. */
@JsonModel
public record BestieGitSessionBinding(
        int version, InvocationIdentity invocation, String session, BestieTaskTranscriptPurge.Ownership owner) {
    public static final String KIND = "git-task-session-binding";

    /** Authenticated launch identity only. Never includes the launch ticket or its credential. */
    @JsonModel
    public record InvocationIdentity(
            String run, String attempt, long generation, String boot, long pid, String processStart) {}
}
