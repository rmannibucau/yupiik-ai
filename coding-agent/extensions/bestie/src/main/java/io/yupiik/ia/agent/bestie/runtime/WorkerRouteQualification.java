/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;

/**
 * Trusted runtime extension, not user/model configuration or an owner assertion.
 * No production route is qualified by default. Implementations must independently qualify the exact
 * serialized body, pinned endpoint/provider (including headers and billing route), literal model and
 * API, tokenizer/server framing, hidden context, ALL billable categories and enforced output cap.
 * Throw if evidence is absent, expired or inapplicable; byte-to-token guesses are not qualification.
 *
 * <p>This callback must not probe services, transmit, execute helpers or activate work. The body is
 * detached from the transport payload. Bounds must cover the whole bill in the ledger's input/output
 * units, including categories absent from ordinary usage. An evidence label alone proves nothing;
 * only an independently validated implementation supplied by trusted composition can grant dispatch.
 * The request describes the requested output cap; its enforcement must be established from the exact
 * body and server contract, not assumed from that field.</p>
 *
 * <p>If effective headers, routing, or hidden context cannot be established from this boundary and
 * independent pinned evidence (for example dynamic header templates), qualification must fail closed.
 * The configured provider object is not proof of the effective remote billing contract.</p>
 */
@FunctionalInterface
public interface WorkerRouteQualification {
    Bounds qualify(ProviderConfiguration provider, ChatCompletionRequest request, ApiFlavor flavor, byte[] exactBody);

    enum Settlement {
        /** Even apparently complete usage cannot refund this attempt. */
        RETAIN_MAXIMUM_DEBT,
        /**
         * The three integral usage counters cover the entire bill: no extra hidden, cache, reasoning,
         * request fee or other unreported categories. Only validated complete receipts can refund.
         */
        COMPLETE_PLAIN_TEXT_TOTAL,
        /** The full context input and inclusive completion count cover the entire bill at the
         * pinned input/output rates, with no distinct cache or reasoning prices or fees.
         * Cache counters are either prompt subsets or exactly the extra input in contextInput. */
        COMPLETE_AGGREGATE_TOTAL
    }

    /** Billable upper bounds, not serialized byte counts. */
    record Bounds(String evidence, long inputTokens, long outputTokens, Settlement settlement) {
        public Bounds {
            if (evidence == null || evidence.isBlank() || inputTokens < 0 || outputTokens < 0 || settlement == null) {
                throw new IllegalArgumentException("Invalid runtime worker qualification");
            }
        }
    }
}
