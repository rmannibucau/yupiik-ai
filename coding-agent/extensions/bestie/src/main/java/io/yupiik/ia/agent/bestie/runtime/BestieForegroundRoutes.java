/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ModelVariantConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Model-free route identity using the shared provider catalog, never its fallback lookup. */
public final class BestieForegroundRoutes {
    // Typed binding materializes this placeholder even when the persona has no model block.
    private static final ModelVariantConfiguration UNSET_MODEL =
            new ModelVariantConfiguration("default", null, null, null, -1, "", "");

    private final ProviderManager providers;
    private final JsonMapper mapper;

    public BestieForegroundRoutes(final ProviderManager providers, final JsonMapper mapper) {
        this.providers = Objects.requireNonNull(providers);
        this.mapper = Objects.requireNonNull(mapper);
    }

    /** Immutable expanded prose, not execution or routing authority. */
    public record Profile(String name, String prompt) {
        public Profile {
            if (name == null || name.isBlank() || prompt == null) {
                throw new IllegalArgumentException("Invalid foreground profile");
            }
        }
    }

    /** Only the owner's configured catalog is consulted; never model discovery. */
    public static Profile profile(final CodingAgentConfiguration configuration, final String name) {
        if (name == null) {
            return null;
        }
        if (name.isBlank()) {
            throw new IllegalArgumentException("An exact foreground profile name is required");
        }
        final var catalog = new AgentProvider(configuration);
        final var matches =
                catalog.agents().stream().filter(a -> name.equals(a.name())).toList();
        if (matches.size() != 1) {
            throw new IllegalArgumentException("Unknown or ambiguous foreground profile");
        }
        final var agent = matches.getFirst();
        if (!personaOnly(agent)) {
            throw new IllegalArgumentException(
                    "unsupported-capability: foreground profiles are persona-only; model/tool changes are forbidden");
        }
        // Expand before runtime/cache construction; never reinterpret the result as a path.
        return new Profile(name, catalog.resolvePrompt(agent));
    }
    /** List structurally eligible names without expanding prompts or opening prompt files. */
    public static List<String> personas(final CodingAgentConfiguration configuration) {
        final var byName = new HashMap<String, Boolean>();
        for (final var agent : new AgentProvider(configuration).agents()) {
            if (agent.name() != null && !agent.name().isBlank()) {
                byName.merge(agent.name(), personaOnly(agent), (first, duplicate) -> false);
            }
        }
        return byName.entrySet().stream()
                .filter(Map.Entry::getValue)
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
    }

    private static boolean personaOnly(final AgentConfiguration agent) {
        return (agent.model() == null || UNSET_MODEL.equals(agent.model()))
                && (agent.tools() == null || agent.tools().isEmpty());
    }

    public ChatSettings defaults(final CodingAgentConfiguration configuration) {
        final var id = configuration.provider().resolvedDefaultProvider();
        final var provider = providers.providers().stream()
                .filter(p -> Objects.equals(id, p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown foreground distribution default provider"));
        return new ChatSettings(provider.id(), provider.model(), null, null);
    }

    public KnowledgePolicy.Destination destination(final ChatSettings settings) {
        if (settings == null
                || settings.providerId() == null
                || settings.providerId().isBlank()
                || settings.model() == null
                || settings.model().isBlank()) {
            throw new IllegalArgumentException("Foreground requires an exact provider and literal model");
        }
        final var model = literalModel(settings);
        final var provider = providers.providers().stream()
                .filter(p -> settings.providerId().equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown foreground provider"));
        return BestieWorkerSessionFactory.knowledgeDestination(
                provider.id(), BestieConfigurationFingerprint.digest(mapper, provider), model);
    }

    /** Core children spell an already selected route as $provider/model; no lookup or fallback. */
    public static String literalModel(final ChatSettings settings) {
        final var model = settings.model();
        if (model != null && model.startsWith("$")) {
            final var prefix = "$" + settings.providerId() + "/";
            if (settings.providerId() == null
                    || settings.providerId().isBlank()
                    || !model.startsWith(prefix)
                    || model.length() == prefix.length()) {
                throw new IllegalArgumentException("Child route reference differs from its explicit provider");
            }
            return model.substring(prefix.length());
        }
        return model;
    }
}
