/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.llm;

import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.model.Usage;

/** Trusted task-only dispatch boundary, shared by all calls of one isolated client, not a round listener.
 * One reservation per explicit YCA attempt; internal HTTP recovery is part of that attempt.
 * A reservation is not proof of delivery: failures after a partial/full write remain ambiguous.
 * Transport support never substitutes for exact provider, tokenizer or billable framing qualification.
 */
public interface TaskDispatchBudget {
    /** A confirmed reservation denial, whose safe diagnostic survives the associated revocation. */
    final class ReservationDenied extends LlmProtocolException {
        public ReservationDenied(final String safeMessage) {
            super(safeMessage);
        }
    }

    /** Use the owner-configured dialect and credential helpers with an individually authorized POST. */
    default boolean sharedDialect() {
        return false;
    }

    /** Report observed usage without treating it as a monetary settlement. */
    default void observeUsage(final String operation, final Usage usage) {}

    /** Whether the normal YCA retry loop may request another reservation. */
    default boolean allowsRetries() {
        return true;
    }

    /** Maximum serialized UTF-8 request body bytes, not a provider-independent token guarantee.
     * The trusted reserve implementation must separately qualify tokenizer/framing and pricing.
     */
    long inputLimit();

    int outputLimit();

    /** Must validate the exact provider endpoint, model, headers, tokenizer/framing and price route,
     * then durably reserve before returning a non-null operation id. Throw to deny transmission.
     * No release is implied by an error, cancellation or missing/untrustworthy usage.
     */
    String reserve(ChatCompletionRequest request, ProviderConfiguration provider, ApiFlavor flavor);

    /** Exact encoded body, supplied before transport. The default preserves existing task budgets.
     * Implementations requiring tokenizer/framing qualification must override this boundary.
     * The byte array is detached from the transmitted payload.
     */
    default String reserveWire(
            final ChatCompletionRequest request,
            final ProviderConfiguration provider,
            final ApiFlavor flavor,
            final byte[] body) {
        return reserve(request, provider, flavor);
    }

    /** Receives only complete, consistent, nonnegative plain-text usage within the dispatch bounds.
     * Missing, partial, cached, reasoning or out-of-bound usage retains the reservation.
     * Counters are provider reports, not independently verified billing evidence.
     */
    void settle(String operation, Usage usage);

    /** Receives a validated wire breakdown. The default retains the reservation; settlement requires
     * a per-attempt qualification proving that the ledger's rates and units cover the complete bill. */
    default void settleDetailedUsage(final String operation, final Usage usage) {}
}
