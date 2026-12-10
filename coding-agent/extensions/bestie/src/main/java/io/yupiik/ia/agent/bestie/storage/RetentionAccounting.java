/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.storage;

import java.util.List;
import java.util.Map;

/** Read-only owner decisions, not purge authorizations or privacy/process completion receipts. */
public final class RetentionAccounting {
    private RetentionAccounting() {}

    public enum Disposition {
        RECLAIMABLE,
        PROTECTED,
        UNKNOWN
    }

    /** One committed PUT receipt. Expired means cleanup debt, including debt blocked by a hold. */
    public record Claim(
            String transactionId, Disposition disposition, boolean expired, String expiresAt, String reason) {}

    /** Sizes count immutable blob payloads once by digest, not PUT references or filesystem blocks. */
    public record Plan(
            long revision,
            long reclaimableBytes,
            long protectedBytes,
            long unknownBytes,
            long pendingCleanupBytes,
            long pendingCleanupBlobs,
            long pendingPurgeIntents,
            Map<String, Long> reasons) {
        public Plan {
            reasons = Map.copyOf(reasons);
        }
    }

    public record OwnerPlan(List<Claim> claims, Map<String, Object> metadata) {
        public OwnerPlan {
            claims = List.copyOf(claims);
            metadata = Map.copyOf(metadata);
        }
    }
}
