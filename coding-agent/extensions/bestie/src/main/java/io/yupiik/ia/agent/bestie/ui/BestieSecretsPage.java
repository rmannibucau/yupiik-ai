/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.bestie.bootstrap.BestieVaultService;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Write-only owner port. Never persists request bodies or returns values/passwords in receipts. */
@ApplicationScoped
public class BestieSecretsPage implements BestieManagement.Port {
    private final BestieManagement.Owner owner;
    private final Supplier<Pkcs12Vault> vault;
    private final BestieVaultPrompts prompts;
    private final Executor executor;
    private final Consumer<String> protect;
    private volatile boolean opened;

    public BestieSecretsPage(
            final BestieManagement.Owner owner,
            final BestieVaultService vault,
            final BestieVaultPrompts prompts,
            final ExecutorService executor,
            final SecretRegistry secrets) {
        // Only the generated delegating subclass supplies null dependencies.
        this.owner = owner;
        this.vault = vault == null ? null : vault::vault;
        this.prompts = prompts;
        this.executor = executor;
        this.protect = secrets == null ? null : value -> secrets.registerMandatoryValues(value);
    }

    public static BestieSecretsPage standalone(
            final BestieManagement.Owner owner,
            final Supplier<Pkcs12Vault> vault,
            final BestieVaultPrompts prompts,
            final Executor executor,
            final Consumer<String> protect) {
        return new BestieSecretsPage(owner, vault, prompts, executor, protect);
    }

    private BestieSecretsPage(
            final BestieManagement.Owner owner,
            final Supplier<Pkcs12Vault> vault,
            final BestieVaultPrompts prompts,
            final Executor executor,
            final Consumer<String> protect) {
        this.owner = Objects.requireNonNull(owner);
        this.vault = Objects.requireNonNull(vault);
        this.prompts = Objects.requireNonNull(prompts);
        this.executor = Objects.requireNonNull(executor);
        this.protect = Objects.requireNonNull(protect);
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner caller, final String target) {
        authorize(caller);
        if ("names".equals(target)) {
            return readNames();
        }
        // Navigation and polling never create a vault or request an unlock.
        if (!opened) {
            return CompletableFuture.completedFuture(view("locked", List.of(), "locked"));
        }
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        if (!vault.get().isUnlocked()) {
                            opened = false;
                            return view("locked", List.of(), "locked");
                        }
                        final var catalog = vault.get().management().list();
                        final var rows = catalog.entries().stream()
                                .map(entry -> new BestieManagement.Row(
                                        entry.name(),
                                        entry.revision(),
                                        entry.name(),
                                        Map.of("preview", entry.preview()),
                                        List.of(BestieManagement.Action.SAVE, BestieManagement.Action.DELETE)))
                                .toList();
                        return view(catalog.revision(), rows, "available");
                    } catch (final RuntimeException unavailable) {
                        opened = false;
                        return view("locked", List.of(), "locked");
                    }
                },
                executor);
    }

    /** Completion uses retained, authenticated identities, never the preview-producing catalog. */
    private CompletionStage<BestieManagement.View> readNames() {
        if (!opened) {
            return CompletableFuture.completedFuture(namesView("locked", List.of(), "locked"));
        }
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        final var catalog = vault.get().revisions();
                        final var rows = catalog.entries().entrySet().stream()
                                .sorted(Map.Entry.comparingByKey())
                                .limit(Pkcs12Vault.MAX_ENTRIES)
                                .map(entry -> new BestieManagement.Row(
                                        entry.getKey(), entry.getValue(), entry.getKey(), Map.of(), List.of()))
                                .toList();
                        return namesView(catalog.revision(), rows, "available");
                    } catch (final RuntimeException unavailable) {
                        opened = false;
                        return namesView("locked", List.of(), "locked");
                    }
                },
                executor);
    }

    private BestieManagement.View namesView(
            final String revision, final List<BestieManagement.Row> rows, final String status) {
        return new BestieManagement.View(
                "secrets",
                revision,
                status,
                "Names only; unavailable while locked. Suggestions are not task credential grants.",
                rows,
                List.of());
    }

    private BestieManagement.View view(
            final String revision, final List<BestieManagement.Row> entries, final String status) {
        final var rows = new ArrayList<>(entries);
        final var challenge = prompts.challenge();
        if (challenge != null) {
            rows.add(new BestieManagement.Row(
                    challenge.id(),
                    revision,
                    "Unlock password required",
                    Map.of("challengeId", challenge.id(), "purpose", challenge.purpose()),
                    List.of()));
        }
        return new BestieManagement.View(
                "secrets",
                revision,
                status,
                "Values cannot be retrieved. Task use requires a separate explicit grant.",
                rows,
                opened
                        ? List.of(BestieManagement.Action.SAVE, BestieManagement.Action.LOCK)
                        : List.of(BestieManagement.Action.UNLOCK));
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner caller, final BestieManagement.Command command) {
        authorize(caller);
        if (!"secrets".equals(command.page()) || !command.consent()) {
            throw new SecurityException("Explicit owner action required");
        }
        switch (command.action()) {
            case LOCK -> {
                opened = false;
                prompts.cancel();
                vault.get().lock();
                return CompletableFuture.completedFuture(result("locked"));
            }
            case UNLOCK -> {
                if (command.input().isEmpty()) {
                    vault.get().unlock().whenComplete((ignored, failure) -> opened = failure == null);
                } else {
                    if (!Set.of("challengeId", "password", "cancel")
                                    .containsAll(command.input().keySet())
                            || !(command.input().get("challengeId") instanceof String challenge)) {
                        throw new IllegalArgumentException("Invalid vault input");
                    }
                    final var cancel = Boolean.TRUE.equals(command.input().get("cancel"));
                    final var input = command.input().get("password");
                    if (!cancel && (!(input instanceof String) || ((String) input).length() > 4096)) {
                        throw new IllegalArgumentException("Invalid vault input");
                    }
                    prompts.answer(challenge, cancel ? null : ((String) input).toCharArray());
                }
                return CompletableFuture.completedFuture(result(opened ? "unlocked" : "unlock-pending"));
            }
            case SAVE, DELETE -> {
                if (!opened
                        || !Set.of("value").containsAll(command.input().keySet())
                        || command.action() == BestieManagement.Action.DELETE
                                && !command.input().isEmpty()) {
                    throw new SecurityException("Vault is locked or input is invalid");
                }
                final char[] value;
                if (command.action() == BestieManagement.Action.SAVE) {
                    if (!(command.input().get("value") instanceof String text)
                            || text.length() > Pkcs12Vault.MAX_SECRET_BYTES) {
                        throw new IllegalArgumentException("Invalid secret input");
                    }
                    value = text.toCharArray();
                    protect.accept(text);
                } else {
                    value = null;
                }
                // Blocking password acquisition belongs to an executor, never the HTTP/UI event loop.
                return CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                authorize(caller);
                                if (!vault.get().isUnlocked()) {
                                    opened = false;
                                    return result("locked");
                                }
                                final var catalog = vault.get().management().list();
                                final var selected = catalog.entries().stream()
                                        .filter(entry -> entry.name().equals(command.target()))
                                        .findFirst();
                                if (!catalog.revision().equals(command.expectedRevision())
                                        || !selected.map(entry -> entry.revision())
                                                .orElse(catalog.revision())
                                                .equals(command.targetRevision())
                                        || value == null && selected.isEmpty()) {
                                    return result("stale-revision");
                                }
                                if (value == null) {
                                    vault.get().management().remove(command.target(), command.expectedRevision());
                                } else {
                                    vault.get().management().put(command.target(), value, command.expectedRevision());
                                }
                                return result("saved");
                            } catch (final RuntimeException unavailable) {
                                return result("not-confirmed");
                            } finally {
                                if (value != null) {
                                    Arrays.fill(value, '\0');
                                }
                            }
                        },
                        executor);
            }
            default -> throw new SecurityException("Unsupported secrets operation");
        }
    }

    private BestieManagement.Result result(final String status) {
        return new BestieManagement.Result(
                status, "Reload metadata before another mutation; no values are returned.", Map.of());
    }

    private void authorize(final BestieManagement.Owner caller) {
        if (!owner.equals(caller)) {
            throw new SecurityException("Owner authentication required");
        }
    }
}
