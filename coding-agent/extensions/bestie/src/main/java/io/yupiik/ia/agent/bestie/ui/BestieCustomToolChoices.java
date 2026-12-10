/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

/** Read-only, policy-filtered discovery. Selection is never execution, trust or an admission grant. */
public final class BestieCustomToolChoices implements BestieManagement.Port {
    public static final String PAGE = "custom-tools";
    private final CustomToolCatalog catalog;
    private final BooleanSupplier enabled;
    private final BiFunction<BestieManagement.Owner, String, Set<String>> allowedTools;

    /** The owner-side policy adapter must return exact tool names, or an empty set for unknown policies.
     * It must not activate a runtime, resolve credentials or accept authority from the draft.
     */
    public BestieCustomToolChoices(
            final CustomToolCatalog catalog,
            final BooleanSupplier enabled,
            final BiFunction<BestieManagement.Owner, String, Set<String>> allowedTools) {
        this.catalog = catalog;
        this.enabled = enabled;
        this.allowedTools = allowedTools;
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String policy) {
        // No policy means no selectable tools, not an unrestricted catalog fallback.
        final var allowed = policy.isBlank() ? Set.<String>of() : allowedTools.apply(owner, policy);
        final var active = enabled.getAsBoolean();
        final var rows = catalog.tools().stream()
                .map(tool -> tool.descriptor())
                .filter(tool -> allowed.contains(tool.name()))
                .limit(1000)
                .map(tool -> new BestieManagement.Row(
                        tool.name(),
                        tool.revision(),
                        tool.name(),
                        Map.of(
                                "name", tool.name(),
                                "description", tool.description(),
                                "readonly", tool.readonly(),
                                "enabled", active,
                                "trust", "custom:" + tool.name()),
                        List.of()))
                .toList();
        return completedFuture(new BestieManagement.View(
                PAGE,
                "observation",
                active ? "available" : "disabled",
                "Select an execution policy to discover its exact custom tool names. "
                        + "Readonly is a declaration, not a confinement guarantee. "
                        + "Trust keys require a separate exact owner opt-in; discovery grants no authority.",
                rows,
                List.of()));
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        throw new SecurityException("Custom tool discovery is read-only");
    }
}
