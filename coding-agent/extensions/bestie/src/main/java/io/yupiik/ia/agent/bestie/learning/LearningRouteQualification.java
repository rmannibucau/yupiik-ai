/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;

/**
 * Trusted runtime extension, NOT a user-configurable guarantee or a tokenizer implementation.
 * No generic/remote provider is qualified by default. Implementations must independently establish
 * a finite bound for the exact bytes, endpoint, headers, model and API, including server framing,
 * hidden context, output enforcement and ALL billable categories. Throw when evidence is absent,
 * expired or inapplicable. A price review or owner assertion cannot establish this contract.
 *
 * <p>The parent integration hook is a Fusion bean implementing this interface. It must bind its
 * tokenizer/server billing contract to the pinned provider fingerprint and literal model and must
 * not probe a provider, execute helpers or transmit from this callback. It is called for each actual
 * attempt before the durable consent/disclosure/budget recheck. The supplied body is a detached copy;
 * changing it cannot change the transmitted request.</p>
 */
@FunctionalInterface
public interface LearningRouteQualification {
    Bounds qualify(ProviderConfiguration provider, String model, ApiFlavor flavor, byte[] exactBody);

    /**
     * COMPLETE_PLAIN_TEXT_TOTAL means the three integral usage counters account for the entire bill
     * (no hidden/cache/reasoning/request fee categories), and can support settlement after successful
     * validation/publication if core also qualifies the plain completions receipt. Other dialects
     * and merely observed usage retain the maximum debt.
     */
    enum Settlement {
        RETAIN_MAXIMUM_DEBT,
        COMPLETE_PLAIN_TEXT_TOTAL
    }

    /** Upper bounds in billable tokens, not bytes; evidence identifies the independently reviewed
     * runtime contract. Input includes every framing/hidden token, output includes every billable
     * generated token. The ledger currently supports only input <= 6000 and output <= requested cap.
     */
    record Bounds(String evidence, long inputTokens, long outputTokens, Settlement settlement) {
        public Bounds {
            if (evidence == null || evidence.isBlank() || inputTokens < 0 || outputTokens < 0 || settlement == null) {
                throw new IllegalArgumentException("Invalid runtime learning qualification");
            }
        }
    }
}
