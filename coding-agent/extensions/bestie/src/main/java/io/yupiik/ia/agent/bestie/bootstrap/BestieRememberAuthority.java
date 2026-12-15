/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Trusted, model-free route/policy resolution. This service does not itself confer human authority. */
public final class BestieRememberAuthority {
    private final BestieConfigurationService configuration;
    private final CodingAgentConfiguration runtime;
    private final JsonMapper mapper;
    private final StaticReportSanitizer.SecretCheck secrets;

    public BestieRememberAuthority(
            final BestieConfigurationService configuration,
            final CodingAgentConfiguration runtime,
            final JsonMapper mapper,
            final StaticReportSanitizer.SecretCheck secrets) {
        this.configuration = Objects.requireNonNull(configuration);
        this.runtime = Objects.requireNonNull(runtime);
        this.mapper = Objects.requireNonNull(mapper);
        this.secrets = Objects.requireNonNull(secrets);
    }

    public boolean safeText(final String text) {
        return secrets.safe(text);
    }

    /** Resolve only an exact owner-selected configured name, never policy JSON or an endpoint from input. */
    public Selection resolve(final String policyId, final String modelRef, final Instant now) {
        final var current = configuration.resolve();
        final var policy = current.settings().dataPolicies().get(policyId);
        require(policy != null && policy.allowedModelRefs().contains(modelRef), "Named data policy denies route");
        final var separator = modelRef.indexOf('/');
        require(
                modelRef.startsWith("$") && separator > 1 && separator < modelRef.length() - 1,
                "Exact configured provider/model required");
        final var providerId = modelRef.substring(1, separator);
        final var model = modelRef.substring(separator + 1);
        require(!model.startsWith("$") && !model.isBlank(), "Literal model required");
        final var providers = runtime.provider();
        require(providers != null, "Trusted provider configuration required");
        // A file edit cannot silently use the old process's endpoint/account under a new policy.
        // Unspecified fields retain trusted runtime defaults/overrides; specified fields must agree.
        require(
                matches(
                        current.effective().getOrDefault("provider", Map.of()),
                        mapper.fromString(Object.class, mapper.toString(providers))),
                "Provider configuration changed; restart with current trusted configuration");
        final var catalog =
                providers.providers() == null || providers.providers().isEmpty()
                        ? List.of(providers.asSingleProvider())
                        : providers.providers();
        final var selected =
                catalog.stream().filter(p -> providerId.equals(p.id())).toList();
        require(selected.size() == 1, "Unique exact configured provider required");
        final var providerDigest = BestieConfigurationFingerprint.digest(mapper, selected.getFirst());
        final var destination = BestieWorkerSessionFactory.knowledgeDestination(providerId, providerDigest, model);
        // Active explicit knowledge is not routine session/report history. Remember does not
        // authorize inferred learning, and routine history age must not expire a protected directive.
        final var restriction = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                policyId, current.snapshot().revision(), List.of(destination), false, true, Long.MAX_VALUE)));
        return new Selection(current.snapshot().revision(), restriction, destination);
    }

    /** Recheck immediately before publication; no stale-success fallback on configuration errors. */
    public void revalidate(final Selection selection) {
        require(
                configuration.resolve().snapshot().revision().equals(selection.configurationRevision()),
                "Configuration changed during remember; refresh and use a new request identity");
    }

    private boolean matches(final Object expected, final Object actual) {
        if (expected instanceof Map<?, ?> map) {
            return actual instanceof Map<?, ?> values
                    && map.entrySet().stream()
                            .allMatch(e ->
                                    values.containsKey(e.getKey()) && matches(e.getValue(), values.get(e.getKey())));
        }
        if (expected instanceof List<?> list) {
            if (!(actual instanceof List<?> values) || list.size() != values.size()) {
                return false;
            }
            for (int i = 0; i < list.size(); i++) {
                if (!matches(list.get(i), values.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(expected, actual);
    }

    public record Selection(
            String configurationRevision, KnowledgePolicy policy, KnowledgePolicy.Destination destination) {}
}
