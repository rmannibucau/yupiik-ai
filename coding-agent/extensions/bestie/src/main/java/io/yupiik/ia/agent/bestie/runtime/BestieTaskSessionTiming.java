/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Runtime clock only, after actual creation/forced append/resource-drained close. Legacy stays unknown. */
@JsonModel
public record BestieTaskSessionTiming(
        BestieTaskTranscriptPurge.Ownership owner,
        String createdAt,
        String lastAppendAt,
        String closedAt,
        String expiresAt) {}
