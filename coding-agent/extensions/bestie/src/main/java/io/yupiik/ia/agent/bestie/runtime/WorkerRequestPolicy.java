/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.TaskTransportQualification;
import java.net.URI;

/**
 * Owner-only execution policy, never a tokenizer or server-cap qualification.
 * Null at the policy/pin boundary means the unchanged HARD_QUALIFIED mode.
 * FREE_REQUEST_COUNT records token usage as UNQUALIFIED (not zero), with no token refund/debt.
 * Long.MAX_VALUE is the explicit no-hard-token-policy sentinel in the legacy required token fields.
 */
@JsonModel
public record WorkerRequestPolicy(
        @Property(
                documentation =
                        "Request accounting mode: HARD_QUALIFIED enforces hard token ceilings; FREE_REQUEST_COUNT enforces a request count without hard token ceilings.")
        Mode mode,

        @Property(documentation = "Exact configured provider ID for FREE_REQUEST_COUNT mode.")
        String providerId,

        @Property(documentation = "Exact literal model name for FREE_REQUEST_COUNT mode, not a model reference.")
        String model,

        @Property(documentation = "Exact chat completions endpoint URL for FREE_REQUEST_COUNT mode.")
        String endpoint,

        @Property(
                documentation =
                        "Owner declaration that the selected route is FREE, required in FREE_REQUEST_COUNT mode.")
        Billing billing,

        @Property(
                documentation =
                        "Explicitly allow plain HTTP for the exact FREE_REQUEST_COUNT endpoint instead of requiring HTTPS.")
        boolean allowHttp,

        @Property(documentation = "Maximum serialized request size in bytes for FREE_REQUEST_COUNT mode, up to 16 MiB.")
        long maxRequestBytes) {
    public static final String TOKEN_USAGE_PIN = "bestie.worker-token-usage.v1";

    @JsonModel
    public enum Mode {
        HARD_QUALIFIED,
        FREE_REQUEST_COUNT
    }

    @JsonModel
    public enum Billing {
        FREE
    }

    public WorkerRequestPolicy {
        require(mode != null, "explicit worker request mode required");
        if (mode == Mode.FREE_REQUEST_COUNT) {
            require(providerId != null && !providerId.isBlank(), "exact free provider required");
            require(model != null && !model.isBlank() && !model.startsWith("$"), "literal free model required");
            require(billing == Billing.FREE, "owner FREE billing declaration required");
            require(maxRequestBytes > 0 && maxRequestBytes <= 16 * 1024 * 1024, "bounded request bytes required");
            require(endpoint != null, "exact free endpoint required");
            final var uri = URI.create(endpoint);
            require(
                    TaskTransportQualification.endpointRejectionReason(uri) == null,
                    "literal free HTTP(S) endpoint required");
            require("https".equals(uri.getScheme()) || allowHttp, "HTTP requires explicit exact-route opt-in");
            require(uri.getPath().endsWith("/chat/completions"), "literal completions endpoint required");
        } else {
            require(
                    providerId == null
                            && model == null
                            && endpoint == null
                            && billing == null
                            && !allowHttp
                            && maxRequestBytes == 0,
                    "hard-qualified mode cannot carry free grants");
        }
    }

    public boolean countOnly() {
        return mode == Mode.FREE_REQUEST_COUNT;
    }

    /** Recheck the entire immutable provider separately via the admission/session provider digest. */
    public void checkRoute(final ProviderConfiguration provider, final String selectedModel) {
        if (!countOnly()) {
            return;
        }
        require(
                providerId.equals(provider.id()) && model.equals(selectedModel) && endpoint.equals(provider.baseUrl()),
                "free request policy route changed");
        require(
                provider.api() == ApiFlavor.COMPLETIONS
                        && provider.maxConcurrent() == 1
                        && provider.timeoutSeconds() > 0,
                "free worker requires serial completions and finite timeout");
    }

    public void checkTask(final TaskDefinition task) {
        if (countOnly()) {
            require(task.limits() != null, "explicit count/deadline limits required");
            checkTokenPolicy(task.limits().maxInputTokens(), task.limits().maxOutputTokens());
        }
    }

    public void checkTokenPolicy(final Long input, final Long output) {
        if (countOnly()) {
            require(
                    input != null && input == Long.MAX_VALUE && output != null && output == Long.MAX_VALUE,
                    "free/count mode cannot enforce a hard token policy; explicitly use Long.MAX_VALUE for both token"
                            + " ceilings");
        }
    }

    private static void require(final boolean condition, final String reason) {
        if (!condition) {
            throw new IllegalArgumentException("unsupported-capability: " + reason);
        }
    }
}
