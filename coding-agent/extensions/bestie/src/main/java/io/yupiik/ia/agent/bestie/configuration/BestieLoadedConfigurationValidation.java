/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.isExactModelRef;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskDirectories;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.net.URI;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Local preflight of an existing invocation snapshot. It never opens configuration files or a provider client. */
public final class BestieLoadedConfigurationValidation {
    public List<String> validate(
            final Map<String, Object> document,
            final JsonMapper mapper,
            final BestieProductProfile profile,
            final ProviderManager providers) {
        final var issues = new ArrayList<String>();
        final var bestie = section(document, "bestie", issues);
        try {
            BestieWebConfiguration.chat(bestie);
        } catch (final IllegalArgumentException invalid) {
            issues.add("Invalid bestie.management.chat settings; use AUTO or a boolean and exact route IDs.");
        }
        try {
            BestieWebConfiguration.jwt(bestie);
        } catch (final IllegalArgumentException invalid) {
            issues.add(invalid.getMessage()); // JWT validation errors contain paths, not input values.
        }
        try {
            // Preserve absent optional sections just as the runtime document projection does.
            final var settings = mapper.fromString(BestieConfiguration.class, mapper.toString(bestie));
            new BestieSettingsValidation().validate(settings);
        } catch (final IllegalArgumentException | DateTimeException invalid) {
            // Some parser exceptions contain the original input; don't print loaded values.
            issues.add("Bestie settings failed semantic validation; review retention, limits, and policy references.");
        }
        final var available = providers.providers();
        final var defaults = providers.resolveDefault();
        if (!validProvider(defaults.provider()) || defaults.model().isBlank()) {
            issues.add(
                    "Default LLM route is not configured; set a provider, its HTTP(S) endpoint, and a default model.");
        }

        directory(profile.home(), "Bestie home", false, BestieTaskDirectories::validateScratch, issues);
        final var root = profile.home().resolve("tasks");
        final var safeRoot = directory(root, "Bestie task root", true, BestieTaskDirectories::validateTaskRoot, issues);
        final var tasks = section(bestie, "tasks", issues);
        final var policies = section(bestie, "executionPolicies", issues);
        final var projects = section(bestie, "projects", issues);
        tasks.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            final var id = entry.getKey();
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
                issues.add("A saved task has an invalid ID; expected 1–64 letters, digits, underscores or hyphens.");
                return;
            }
            final var label = "Task " + id;
            if (safeRoot) {
                directory(root.resolve(id), label + " scratch", true, BestieTaskDirectories::validateScratch, issues);
            }
            if (!(entry.getValue() instanceof Map<?, ?> task)) {
                issues.add(label + " must be a configuration object.");
                return;
            }
            if (!validRoute(available, task.get("modelRef"))) {
                issues.add(label
                        + " requires modelRef in the form $provider-id/model with a configured provider endpoint.");
            }
            if (!validOptionalCompactionRoute(available, task.get("compactionModelRef"))) {
                issues.add(label + " has an invalid or unavailable compactionModelRef.");
            }
            if (task.get("fallbackModelRefs") != null
                    && (!(task.get("fallbackModelRefs") instanceof List<?> fallbacks)
                            || fallbacks.stream().anyMatch(ref -> !validRoute(available, ref)))) {
                issues.add(label + " has an invalid or unavailable fallback model route.");
            }
            if (!(task.get("project") instanceof String project) || !projects.containsKey(project)) {
                issues.add(label + " must reference a configured project.");
            }
            if (!(task.get("executionPolicy") instanceof String policy) || !policies.containsKey(policy)) {
                issues.add(label + " must reference a configured execution policy.");
            }
        });
        if (section(bestie, "automations", issues).values().stream()
                .anyMatch(definition -> definition instanceof Map<?, ?> automation
                        && automation.get("action") instanceof Map<?, ?> action
                        && !validOptionalCompactionRoute(available, action.get("compactionModelRef")))) {
            issues.add("An inline automation task has an invalid or unavailable compactionModelRef.");
        }
        return List.copyOf(issues);
    }

    private boolean validOptionalCompactionRoute(final List<ProviderConfiguration> providers, final Object value) {
        return value == null
                || value instanceof String ref
                        && (ref.isBlank() || (isExactModelRef(ref) && validRoute(providers, ref)));
    }

    private boolean validRoute(final List<ProviderConfiguration> providers, final Object value) {
        if (!(value instanceof String ref) || !ref.startsWith("$")) {
            return false;
        }
        final var slash = ref.indexOf('/');
        return slash > 1
                && !ref.substring(slash + 1).isBlank()
                && providers.stream().anyMatch(p -> ref.substring(1, slash).equals(p.id()) && validProvider(p));
    }

    private boolean validProvider(final ProviderConfiguration provider) {
        if (provider == null || provider.baseUrl() == null) {
            return false;
        }
        try {
            final var uri = URI.create(provider.baseUrl());
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (final IllegalArgumentException invalid) {
            return false;
        }
    }

    private Map<String, Object> section(final Map<String, Object> parent, final String key, final List<String> issues) {
        final var value = parent.get(key);
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?>)) {
            issues.add("Bestie " + key + " must be a configuration object.");
            return Map.of();
        }
        return object(value);
    }

    private boolean directory(
            final Path path,
            final String label,
            final boolean optional,
            final DirectoryCheck check,
            final List<String> issues) {
        try {
            check.validate(path);
            return true;
        } catch (final NoSuchFileException missing) {
            if (optional) {
                return true;
            }
        } catch (final IOException | UnsupportedOperationException | SecurityException invalid) {
            // Report the requirement rather than echoing a filesystem exception or symlink destination.
        }
        issues.add(label + " at " + path + " must be a canonical, current-user-owned POSIX directory"
                + (label.equals("Bestie task root") ? " with safe permissions (use 0700)." : " with mode 0700."));
        return false;
    }

    @FunctionalInterface
    private interface DirectoryCheck {
        Path validate(Path path) throws IOException;
    }
}
