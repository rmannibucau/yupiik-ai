/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieLearningLimitsConfiguration.DEFAULT_OUTPUT_TOKENS;
import static io.yupiik.ia.agent.bestie.configuration.BestieLearningLimitsConfiguration.RESERVED_INPUT_TOKENS;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@DefaultScoped
@Command(
        name = {"bestie", "config", "wizard"},
        description = "Guide provider and learning setup, preview changes, and save only with owner approval.")
public class BestieConfigWizardCommand implements Runnable {
    private final BestieConfigurationService service;
    private final BestieProductProfile profile;
    private final Stdout stdout;
    private final JsonMapper mapper;

    public BestieConfigWizardCommand(
            final Conf options,
            final BestieConfigurationService service,
            final BestieProductProfile profile,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.service = service;
        this.profile = profile;
        this.stdout = stdout;
        this.mapper = mapper;
    }

    @RootConfiguration("bestie.config.wizard")
    public record Conf() {}

    @Override
    public void run() {
        final var console = System.console();
        if (console == null) {
            throw new IllegalStateException("The Bestie configuration wizard requires an interactive terminal");
        }
        runInteractive(console::readLine);
    }

    /** Run against an interactive line source; null means the owner ended the session. */
    public void runInteractive(final Supplier<String> input) {
        final var out = stdout.stream();
        final var resolved = service.resolve();
        final var edits = new LinkedHashMap<String, Object>();
        final var candidate = new LinkedHashMap<>(resolved.overlay());
        final var provider = section(resolved.effective(), "provider");
        final var providers = providers(provider);
        if (providers.isEmpty()) {
            out.println("No named providers. Define a provider in the inherited base, then rerun the wizard.");
            return;
        }
        try {
            out.println("Bestie setup. Enter keeps the suggested value; /cancel discards all changes.");
            out.println("This edits only " + profile.overlay() + "; the inherited base stays unchanged.");
            final var ids = providers.stream().map(p -> (String) p.get("id")).toList();
            final var current = provider.get("defaultProvider");
            final var id = choose(
                    input,
                    out,
                    "Default provider for new Bestie chats",
                    ids,
                    ids.contains(current) ? (String) current : ids.getFirst());
            if (!id.equals(current)) {
                update(candidate, edits, id, "provider", "defaultProvider");
            }
            final var selected = providers.get(ids.indexOf(id));
            final var enforce = choose(
                    input,
                    out,
                    "Bestie dollar budgeting for " + id
                            + " (ignore skips price checks and dollar reservations; you can still be billed; auth is unchanged)",
                    List.of("enforce", "ignore"),
                    resolved.settings().enforcesCostBudget(id) ? "enforce" : "ignore");
            final var keepCost = "enforce".equals(enforce);
            if (keepCost != resolved.settings().enforcesCostBudget(id)) {
                update(candidate, edits, keepCost, "bestie", "providerOverrides", id, "enforceCostBudget");
            }
            final var learning = choose(
                    input,
                    out,
                    "Automated learning (keep existing settings, disable it, or configure review-only publication)",
                    List.of("keep", "off", "review"),
                    "keep");
            if ("off".equals(learning)) {
                update(candidate, edits, false, "bestie", "learning", "enabled");
            } else if ("review".equals(learning)) {
                if (keepCost) {
                    throw new IllegalArgumentException(
                            "For cost-enforced learning, configure a reviewed price policy or route qualifier separately. Nothing saved.");
                }
                configureLearning(input, out, resolved, candidate, edits, id, selected);
            }
            if (candidate.equals(resolved.overlay())) {
                out.println("No configuration changes.");
                return;
            }
            final var encoded = mapper.toString(candidate);
            service.validateOverlay(resolved.snapshot().revision(), encoded);
            out.println("Proposed settings for " + profile.overlay()
                    + " (only changed paths; existing secrets are not shown):");
            edits.forEach((path, value) -> out.println("  " + path + " = " + mapper.toString(value)));
            if ("yes".equals(choose(input, out, "Apply these changes?", List.of("yes", "no"), "no"))) {
                service.importOverlay(resolved.snapshot().revision(), encoded);
                out.println("Saved. No service restarted, provider called, or learning consent granted.");
            } else {
                out.println("No files changed.");
            }
        } catch (final Cancelled ignored) {
            out.println("Cancelled. No files changed.");
        }
    }

    private void configureLearning(
            final Supplier<String> input,
            final PrintStream out,
            final BestieConfigurationService.Resolved resolved,
            final Map<String, Object> candidate,
            final Map<String, Object> edits,
            final String id,
            final Map<String, Object> provider) {
        final var learning = section(section(resolved.effective(), "bestie"), "learning");
        if (learning.get("requestPolicy") != null
                || section(learning, "sources").isEmpty()) {
            throw new IllegalArgumentException(
                    "Review setup needs existing learning sources and no explicit request policy. Nothing saved.");
        }
        final var model = text(
                input,
                out,
                "Literal learning model (not a provider alias)",
                provider.get("model") instanceof String name ? name : "");
        if (model.isBlank() || model.startsWith("$")) {
            throw new IllegalArgumentException("Enter a literal model name. Nothing saved.");
        }
        final var reference = "$" + id + "/" + model;
        final var dataPolicies = section(section(resolved.effective(), "bestie"), "dataPolicies");
        for (final var source : section(learning, "sources").values()) {
            final var policy = object(source).get("dataPolicy");
            if (!(policy instanceof String name)
                    || !(section(dataPolicies, name).get("allowedModelRefs") instanceof List<?> refs)
                    || !refs.contains(reference)) {
                throw new IllegalArgumentException(
                        "Existing source disclosure policies must already allow the exact learning model. Nothing saved.");
            }
        }
        out.println("Review controls publication, not source transmission. Live consent is separate.");
        out.println(
                "Provider caps below are needed by current learning admission. They also affect foreground defaults.");
        final var limits = section(learning, "limits");
        final var requestedOutput = learningLimit(
                input,
                out,
                candidate,
                edits,
                limits,
                "maxOutputTokens",
                "Requested output tokens per learning request (not the foreground cap)",
                DEFAULT_OUTPUT_TOKENS,
                1,
                Integer.MAX_VALUE - RESERVED_INPUT_TOKENS);
        final var minimumContext = RESERVED_INPUT_TOKENS + requestedOutput;
        if (!(provider.get("contextWindow") instanceof Number n && n.longValue() >= minimumContext)) {
            providerCap(
                    input,
                    out,
                    candidate,
                    edits,
                    id,
                    "contextWindow",
                    "Total provider context (input plus output); enter the verified limit, at least " + minimumContext,
                    minimumContext);
        }
        if (!(provider.get("outputTokens") instanceof Number n && n.longValue() >= requestedOutput)) {
            providerCap(
                    input,
                    out,
                    candidate,
                    edits,
                    id,
                    "outputTokens",
                    "Provider output cap; enter a verified limit. A model-level cap does not satisfy learning admission",
                    requestedOutput);
        }
        learningLimit(
                input, out, candidate, edits, limits, "maxAttempts", "Maximum attempts per learning batch", 16, 1, 32);
        learningLimit(
                input,
                out,
                candidate,
                edits,
                limits,
                "maxInputTokens",
                "Learning input admission setting (not a hard token cap in this mode)",
                6000,
                6000,
                Long.MAX_VALUE);
        learningLimit(
                input,
                out,
                candidate,
                edits,
                limits,
                "maxDailyAttempts",
                "Maximum learning attempts per UTC day",
                16,
                1,
                Integer.MAX_VALUE);
        learningLimit(
                input,
                out,
                candidate,
                edits,
                limits,
                "maxDailyInputTokens",
                "Daily input allowance used in conservative admission accounting",
                5_000_000,
                1,
                Long.MAX_VALUE);
        learningLimit(
                input,
                out,
                candidate,
                edits,
                limits,
                "maxDailyOutputTokens",
                "Daily output allowance used in conservative admission accounting",
                1_000_000,
                1,
                Long.MAX_VALUE);
        update(candidate, edits, reference, "bestie", "learning", "modelRef");
        update(candidate, edits, "review", "bestie", "learning", "publication");
        update(candidate, edits, true, "bestie", "learning", "enabled");
    }

    private void providerCap(
            final Supplier<String> input,
            final PrintStream out,
            final Map<String, Object> candidate,
            final Map<String, Object> edits,
            final String id,
            final String key,
            final String label,
            final long min) {
        final var value = number(input, out, label, "", min, Integer.MAX_VALUE);
        final var provider = section(candidate, "provider");
        final var entries = new ArrayList<>(providers(provider));
        final var entry = entries.stream()
                .filter(p -> id.equals(p.get("id")))
                .findFirst()
                .orElseGet(() -> {
                    final var created = new LinkedHashMap<String, Object>();
                    created.put("id", id);
                    entries.add(created);
                    return created;
                });
        entry.put(key, value);
        provider.put("providers", entries);
        candidate.put("provider", provider);
        edits.put("provider.providers[" + id + "]." + key, value);
    }

    private long learningLimit(
            final Supplier<String> input,
            final PrintStream out,
            final Map<String, Object> candidate,
            final Map<String, Object> edits,
            final Map<String, Object> limits,
            final String key,
            final String label,
            final long sample,
            final long min,
            final long max) {
        final var proposed = limits.get(key) instanceof Number n && n.longValue() >= min && n.longValue() <= max
                ? n.longValue()
                : sample;
        final var value = number(input, out, label, Long.toString(proposed), min, max);
        update(candidate, edits, value, "bestie", "learning", "limits", key);
        return value;
    }

    private static long number(
            final Supplier<String> input,
            final PrintStream out,
            final String label,
            final String suggestion,
            final long min,
            final long max) {
        while (true) {
            try {
                final var value = Long.parseLong(text(input, out, label + " (" + min + ".." + max + ")", suggestion));
                if (value >= min && value <= max) {
                    return value;
                }
            } catch (final NumberFormatException ignored) {
                // Explain and ask again.
            }
            out.println("Enter a whole number in the stated range, or /cancel.");
        }
    }

    private static String choose(
            final Supplier<String> input,
            final PrintStream out,
            final String label,
            final List<String> choices,
            final String suggestion) {
        while (true) {
            final var value = text(input, out, label + " (" + String.join(" / ", choices) + ")", suggestion);
            if (choices.contains(value)) {
                return value;
            }
            out.println("Choose one of the listed values, or /cancel.");
        }
    }

    private static String text(
            final Supplier<String> input, final PrintStream out, final String label, final String suggestion) {
        out.print(label + (suggestion.isEmpty() ? "" : " [" + suggestion + "]") + ": ");
        out.flush();
        final var line = input.get();
        if (line == null || "/cancel".equals(line.strip())) {
            throw new Cancelled();
        }
        return line.isBlank() ? suggestion : line.strip();
    }

    private static void update(
            final Map<String, Object> candidate,
            final Map<String, Object> edits,
            final Object value,
            final String... path) {
        var parent = candidate;
        for (int i = 0; i < path.length - 1; i++) {
            final var next = section(parent, path[i]);
            parent.put(path[i], next);
            parent = next;
        }
        if (!value.equals(parent.put(path[path.length - 1], value))) {
            edits.put(String.join(".", path), value);
        }
    }

    private static Map<String, Object> section(final Map<String, Object> parent, final String key) {
        return new LinkedHashMap<>(object(parent.getOrDefault(key, Map.of())));
    }

    private static List<Map<String, Object>> providers(final Map<String, Object> provider) {
        return provider.get("providers") instanceof List<?> entries
                ? entries.stream()
                        .<Map<String, Object>>map(entry -> new LinkedHashMap<String, Object>(object(entry)))
                        .toList()
                : List.of();
    }

    private static final class Cancelled extends RuntimeException {}
}
