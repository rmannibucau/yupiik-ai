/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import io.yupiik.ia.agent.bestie.task.TaskValidationService.ValidationException;

/** Supported schedule types. Manual runs are separate from schedules. */
public enum TriggerKind {
    ONCE("once"),
    INTERVAL("interval"),
    DAILY("daily"),
    CRON("cron");

    private final String wireToken;

    TriggerKind(final String wireToken) {
        this.wireToken = wireToken;
    }

    public String wireToken() {
        return wireToken;
    }

    static TriggerKind fromWireToken(final String token) {
        final var kind = findWireToken(token);
        if (kind == null) {
            throw new ValidationException("invalid-definition", "trigger.type");
        }
        return kind;
    }

    static TriggerKind findWireToken(final String token) {
        for (final var kind : values()) {
            if (kind.wireToken.equals(token)) {
                return kind;
            }
        }
        return null;
    }
}
