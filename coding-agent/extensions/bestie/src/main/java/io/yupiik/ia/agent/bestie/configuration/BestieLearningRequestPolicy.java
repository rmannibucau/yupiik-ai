/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import io.yupiik.ia.agent.core.llm.TaskTransportQualification;
import java.net.URI;
import java.time.Instant;

/** Owner-reviewed request accounting, not a token or server billing guarantee. Absent means hard-qualified. */
@JsonModel
public record BestieLearningRequestPolicy(
        @Property(
                documentation =
                        "Choose FREE_REQUEST_COUNT for a confirmed free service, or PAID_REQUEST_BUDGET to reserve a reviewed amount per request. Neither guarantees how many tokens the service uses.")
        Mode mode,

        @Property(
                documentation =
                        "ID of the provider this policy applies to. Bestie rejects a request to a different provider.")
        String providerId,

        @Property(documentation = "Exact model name as the provider lists it, without a $provider/ prefix.")
        String model,

        @Property(
                documentation =
                        "Exact configured provider address. Bestie derives the chat endpoint using the configured API dialect.")
        String endpoint,

        @Property(
                documentation =
                        "Declare whether the service is FREE or OWNER_PRICED. Use the value that matches the selected mode.")
        Billing billing,

        @Property(
                documentation =
                        "Allow the exact address above to use unencrypted HTTP. Off by default; keep it off unless you trust the connection.")
        boolean allowHttp,

        @Property(
                documentation =
                        "Largest request Bestie may send, from 1 to 32768 bytes. This is a size limit, not a token limit.")
        long maxRequestBytes,

        @Property(documentation = "Maximum time for one batch of learning requests, from 1 to 86400 seconds.")
        // Boxed so omission defaults without treating an explicitly invalid zero as omission.
        Long maxBatchSeconds,

        @Property(
                documentation =
                        "Amount to reserve for one paid request, in millionths of a US dollar. Enter a positive reviewed amount for paid mode; leave it at 0 for free mode.")
        long requestReservationMicros,

        @Property(
                documentation =
                        "Maximum total reservation for one learning batch, in millionths of a US dollar. In paid mode this must cover at least one request; leave it at 0 in free mode. It is not a provider billing cap.")
        Long maxBatchMicros,

        @Property(
                documentation =
                        "Identifier for the price list or price review used to set paid reservations. Leave it unset in free mode.")
        String priceRevision,

        @Property(
                documentation =
                        "Explain which prices and fees your paid reservation covers. Leave this unset in free mode.")
        String priceAssumptions,

        @Property(
                documentation =
                        "UTC date and time when the paid price review expires, such as 2027-01-01T00:00:00Z. Leave it unset in free mode.")
        String priceValidUntil) {
    @JsonModel
    public enum Mode {
        FREE_REQUEST_COUNT,
        PAID_REQUEST_BUDGET,
        COST_BUDGET_DISABLED
    }

    @JsonModel
    public enum Billing {
        FREE,
        OWNER_PRICED
    }

    public BestieLearningRequestPolicy {
        if (maxBatchMicros == null) {
            maxBatchMicros = mode == Mode.PAID_REQUEST_BUDGET ? 2_000_000L : 0L;
        }
        if (mode == null) {
            // Root configuration factories eagerly instantiate nested records even when absent.
            // Only the entirely empty value is normalized to absence by BestieLearningConfiguration.
            require(
                    providerId == null
                            && model == null
                            && endpoint == null
                            && billing == null
                            && !allowHttp
                            && maxRequestBytes == 0
                            && (maxBatchSeconds == null || maxBatchSeconds == 0)
                            && requestReservationMicros == 0
                            && maxBatchMicros == 0
                            && priceRevision == null
                            && priceAssumptions == null
                            && priceValidUntil == null,
                    "Explicit request policy mode required");
            maxBatchSeconds = 0L;
        } else {
            require(providerId != null && !providerId.isBlank(), "Explicit provider required");
            require(model != null && !model.isBlank() && !model.startsWith("$"), "Literal model required");
            require(endpoint != null, "Exact endpoint required");
            final var uri = URI.create(endpoint);
            require(TaskTransportQualification.endpointRejectionReason(uri) == null, "Invalid learning endpoint");
            require("https".equals(uri.getScheme()) || allowHttp, "HTTP requires exact-route opt-in");
            require(maxRequestBytes > 0 && maxRequestBytes <= 32768, "Request bytes must be 1..32768");
            maxBatchSeconds = maxBatchSeconds == null ? 1200L : maxBatchSeconds;
            require(maxBatchSeconds > 0 && maxBatchSeconds <= 86400, "Batch deadline must be 1..86400 seconds");
            if (mode == Mode.COST_BUDGET_DISABLED) {
                require(
                        billing == Billing.OWNER_PRICED
                                && requestReservationMicros == 0
                                && maxBatchMicros == 0
                                && priceRevision == null
                                && priceAssumptions == null
                                && priceValidUntil == null,
                        "Cost bypass cannot carry a price or a monetary reservation");
            } else if (mode == Mode.FREE_REQUEST_COUNT) {
                require(
                        billing == Billing.FREE
                                && requestReservationMicros == 0
                                && maxBatchMicros == 0
                                && priceRevision == null
                                && priceAssumptions == null
                                && priceValidUntil == null,
                        "FREE declaration required; no invented price");
            } else {
                require(
                        billing == Billing.OWNER_PRICED
                                && requestReservationMicros > 0
                                && maxBatchMicros >= requestReservationMicros,
                        "Positive reviewed monetary reservations required");
                require(
                        priceRevision != null
                                && !priceRevision.isBlank()
                                && priceAssumptions != null
                                && !priceAssumptions.isBlank()
                                && priceValidUntil != null,
                        "Reviewed USD price revision, all-charge assumptions and expiry required");
                Instant.parse(priceValidUntil);
            }
        }
    }

    public BestieLearningRequestPolicy(
            final Mode mode,
            final String providerId,
            final String model,
            final String endpoint,
            final Billing billing,
            final boolean allowHttp,
            final long maxRequestBytes,
            final int maxBatchSeconds,
            final long requestReservationMicros,
            final long maxBatchMicros,
            final String priceRevision,
            final String priceAssumptions,
            final String priceValidUntil) {
        this(
                mode,
                providerId,
                model,
                endpoint,
                billing,
                allowHttp,
                maxRequestBytes,
                Long.valueOf(maxBatchSeconds),
                requestReservationMicros,
                maxBatchMicros,
                priceRevision,
                priceAssumptions,
                priceValidUntil);
    }

    public void checkRoute(final ProviderConfiguration provider, final String selectedModel) {
        require(
                mode != null
                        && providerId.equals(provider.id())
                        && model.equals(selectedModel)
                        && endpoint.equals(provider.baseUrl()),
                "Learning request policy route changed");
        final var flavor = ChatRoutes.taskFlavor(provider.api(), endpoint);
        require(
                TaskTransportQualification.endpointRejectionReason(
                                URI.create(ChatRoutes.chatEndpoint(endpoint, flavor)))
                        == null,
                "Invalid learning chat endpoint");
        require(provider.timeoutSeconds() > 0, "Finite provider timeout required");
        require(costBudgetDisabled() || provider.maxConcurrent() == 1, "Serial learning provider required");
    }

    public void checkTime(final Instant now) {
        require(mode != null, "Explicit request policy required");
        require(
                mode != Mode.PAID_REQUEST_BUDGET
                        || Instant.parse(priceValidUntil).isAfter(now),
                "Reviewed price expired");
    }

    /** Derived from trusted provider overrides, never accepted as an owner request-policy mode. */
    public static BestieLearningRequestPolicy costBypass(final ProviderConfiguration provider, final String model) {
        return new BestieLearningRequestPolicy(
                Mode.COST_BUDGET_DISABLED,
                provider.id(),
                model,
                provider.baseUrl(),
                Billing.OWNER_PRICED,
                false,
                32768,
                (Long) null,
                0,
                0L,
                null,
                null,
                null);
    }

    public boolean costBudgetDisabled() {
        return mode == Mode.COST_BUDGET_DISABLED;
    }

    /** Retain the exact endpoint, HTTP opt-in, byte limit and batch deadline of a paid policy. */
    public BestieLearningRequestPolicy withoutCostBudget() {
        if (mode != Mode.PAID_REQUEST_BUDGET) {
            return this;
        }
        return new BestieLearningRequestPolicy(
                Mode.COST_BUDGET_DISABLED,
                providerId,
                model,
                endpoint,
                billing,
                allowHttp,
                maxRequestBytes,
                maxBatchSeconds,
                0,
                0L,
                null,
                null,
                null);
    }

    private static void require(final boolean condition, final String reason) {
        if (!condition) {
            throw new IllegalArgumentException(reason);
        }
    }
}
