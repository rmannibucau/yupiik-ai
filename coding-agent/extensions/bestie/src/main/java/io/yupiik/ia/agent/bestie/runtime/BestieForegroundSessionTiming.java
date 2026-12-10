/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Actual producer events only. Reads, resume and refresh never move creation/admission expiry. */
@JsonModel
public record BestieForegroundSessionTiming(
        BestieOwnedSessionPurge.Ownership owner,
        long generation,
        String createdAt,
        String lastAppendAt,
        String closedAt,
        String expiresAt) {}
