/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import io.yupiik.ia.agent.core.session.SessionStore;
import java.util.List;
import java.util.Objects;

/** Model-free restoration. Presets never confer source, knowledge or execution authority. */
public final class BestieForegroundPresets {
    private BestieForegroundPresets() {}

    public static ChatSettings resolve(
            final SessionStore store, final String resume, final String provider, final String model) {
        return resolve(store, resume, provider, model, null);
    }

    /** An explicit provider change cannot inherit the previous provider's model. */
    public static ChatSettings resolve(
            final SessionStore store,
            final String resume,
            final String provider,
            final String model,
            final ChatSettings defaults) {
        final var explicit = new ChatSettings(provider, model, null, null);
        final var saved = resume == null ? null : store.metadata(resume);
        if (saved != null) {
            requireSupported(saved);
        }
        final var selectedProvider = explicit.providerId() != null
                ? explicit.providerId()
                : saved != null ? saved.provider() : defaults == null ? null : defaults.providerId();
        final var selectedModel = explicit.model() != null
                ? explicit.model()
                : saved != null && Objects.equals(selectedProvider, saved.provider())
                        ? saved.model()
                        : saved == null && defaults != null && Objects.equals(selectedProvider, defaults.providerId())
                                ? defaults.model()
                                : null;
        if (selectedProvider == null
                || selectedProvider.isBlank()
                || selectedModel == null
                || selectedModel.isBlank()) {
            throw new IllegalArgumentException(
                    "An explicit provider and model or supported saved/default route is required");
        }
        return new ChatSettings(selectedProvider, selectedModel, null, null);
    }

    /** Validate restored profiles even when explicitly overridden: corrupted metadata fails closed. */
    public static BestieForegroundRoutes.Profile profile(
            final SessionStore store,
            final String resume,
            final String explicit,
            final CodingAgentConfiguration configuration) {
        final var saved = resume == null ? null : store.metadata(resume);
        BestieForegroundRoutes.Profile restored = null;
        if (saved != null) {
            requireSupported(saved);
            restored = BestieForegroundRoutes.profile(configuration, saved.agent());
        }
        return explicit == null ? restored : BestieForegroundRoutes.profile(configuration, explicit);
    }

    public static void persist(final SessionStore store, final String session, final ChatSettings settings) {
        persist(store, session, settings, null);
    }

    /** Called under foreground ownership only after route validation and runtime construction. */
    public static void persist(
            final SessionStore store,
            final String session,
            final ChatSettings settings,
            final BestieForegroundRoutes.Profile profile) {
        if (settings == null
                || settings.providerId() == null
                || settings.model() == null
                || settings.variant() != null
                || settings.sampling() != null) {
            throw new IllegalArgumentException("Unsupported foreground preset");
        }
        if (!store.metadata(
                session,
                new SessionMetadata(
                        1,
                        settings.providerId(),
                        settings.model(),
                        null,
                        List.of(),
                        profile == null ? null : profile.name(),
                        null,
                        null))) {
            throw new IllegalStateException("Foreground session disappeared before preset persistence");
        }
    }

    private static void requireSupported(final SessionMetadata saved) {
        if (saved.version() != 1
                || saved.variant() != null
                || !saved.sampling().isEmpty()
                || saved.mode() != null
                || saved.systemPrompt() != null) {
            throw new IllegalArgumentException("Unsupported foreground preset; no settings were silently discarded");
        }
    }
}
