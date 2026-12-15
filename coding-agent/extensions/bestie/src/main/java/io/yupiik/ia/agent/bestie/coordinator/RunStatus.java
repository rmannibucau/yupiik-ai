/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Coordinator lifecycle state; wire names are part of the durable journal contract. */
@JsonModel
public enum RunStatus {
    QUEUED("queued"),
    PREPARING("preparing"),
    RUNNING("running"),
    FINISHING("finishing"),
    CANCELLATION_PENDING("cancellation-pending"),
    WAITING("waiting"),
    BLOCKED("blocked"),
    RECONCILIATION_REQUIRED("reconciliation-required"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELLED("cancelled");

    private final String wireName;

    RunStatus(final String wireName) {
        this.wireName = wireName;
    }

    public String toJsonString() {
        return wireName;
    }

    public boolean active() {
        return switch (this) {
            case PREPARING, RUNNING, FINISHING, CANCELLATION_PENDING -> true;
            default -> false;
        };
    }

    public boolean terminal() {
        return switch (this) {
            case SUCCEEDED, FAILED, CANCELLED -> true;
            default -> false;
        };
    }
}
