/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

/** Typed unattended denial: never a pending approval and never a host retry. */
public final class TaskSandboxDeniedException extends SecurityException {
    private final String scopeId;
    private final String reason;

    public TaskSandboxDeniedException(final String scopeId, final String reason, final String target) {
        super("Task sandbox denied [" + scopeId + ", " + reason + "]: " + target);
        this.scopeId = scopeId;
        this.reason = reason;
    }

    public String scopeId() {
        return scopeId;
    }

    public String reason() {
        return reason;
    }
}
