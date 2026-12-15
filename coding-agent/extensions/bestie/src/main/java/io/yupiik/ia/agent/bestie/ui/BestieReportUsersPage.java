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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Management-authenticated, write-only report accounts; never logs or persists commands/receipts. */
@ApplicationScoped
public class BestieReportUsersPage implements BestieManagement.Port {
    private final BestieManagement.Owner owner;
    private final Supplier<Pkcs12Vault> vault;
    private final Executor executor;
    private final Consumer<String> protect;

    public BestieReportUsersPage(
            final BestieManagement.Owner owner,
            final BestieVaultService vault,
            final ExecutorService executor,
            final SecretRegistry secrets) {
        this(
                owner,
                vault == null ? null : vault::vault,
                executor,
                secrets == null ? null : value -> secrets.registerMandatoryValues(value));
    }

    public static BestieReportUsersPage standalone(
            final BestieManagement.Owner owner,
            final Supplier<Pkcs12Vault> vault,
            final Executor executor,
            final Consumer<String> protect) {
        return new BestieReportUsersPage(owner, vault, executor, protect);
    }

    private BestieReportUsersPage(
            final BestieManagement.Owner owner,
            final Supplier<Pkcs12Vault> vault,
            final Executor executor,
            final Consumer<String> protect) {
        this.owner = owner;
        this.vault = vault;
        this.executor = executor;
        this.protect = protect;
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner caller, final String target) {
        authorize(caller);
        if (!target.isEmpty()) {
            throw new IllegalArgumentException("Report users are a username-only catalog");
        }
        return CompletableFuture.supplyAsync(
                () -> {
                    final var store = vault.get();
                    if (!store.isUnlocked()) {
                        return new BestieManagement.View(
                                "report-users",
                                "locked",
                                "locked",
                                "Unlock the vault in Secrets, then refresh. Report accounts are separate from management access.",
                                List.of(),
                                List.of());
                    }
                    return new BestieManagement.View(
                            "report-users",
                            "accounts",
                            "available",
                            "Viewer and Admin accounts. Passwords cannot be retrieved or changed; remove and recreate an account.",
                            store.reportIdentities().stream()
                                    .sorted(Comparator.comparing(Pkcs12Vault.ReportIdentity::username))
                                    .map(identity -> new BestieManagement.Row(
                                            identity.username(),
                                            identity.revision().toString(),
                                            identity.username(),
                                            Map.of("role", identity.role().name()),
                                            List.of(
                                                    BestieManagement.Action.DELETE,
                                                    BestieManagement.Action.CHANGE_ROLE)))
                                    .toList(),
                            List.of(BestieManagement.Action.SAVE));
                },
                executor);
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner caller, final BestieManagement.Command command) {
        authorize(caller);
        if (!"report-users".equals(command.page()) || !command.consent()) {
            throw new SecurityException("Explicit owner action required");
        }
        final var create = command.action() == BestieManagement.Action.SAVE;
        final var change = command.action() == BestieManagement.Action.CHANGE_ROLE;
        final var fields = command.input().keySet();
        if ((!create && !change && command.action() != BestieManagement.Action.DELETE)
                || !(create
                        ? fields.equals(Set.of("password")) || fields.equals(Set.of("password", "role"))
                        : fields.equals(change ? Set.of("role") : Set.of()))
                || command.target().isEmpty()) {
            throw new IllegalArgumentException("Invalid report account request");
        }
        final var role =
                Pkcs12Vault.ReportRole.valueOf(String.valueOf(command.input().getOrDefault("role", "VIEWER")));
        final String password;
        if (create) {
            if (!(command.input().get("password") instanceof String text)
                    || text.isEmpty()
                    || text.length() > Pkcs12Vault.MAX_REPORT_PASSWORD_CHARS) {
                throw new IllegalArgumentException("Invalid report password");
            }
            password = text;
            protect.accept(password);
        } else {
            password = null;
        }
        // Persistence may reacquire the vault password. The existing Secrets challenge UI handles it;
        // unattended mode keeps its systemd credential backend, with no browser/prompt fallback.
        return CompletableFuture.supplyAsync(
                () -> {
                    authorize(caller);
                    final var store = vault.get();
                    if (!store.isUnlocked()) {
                        throw new SecurityException("Vault is locked");
                    }
                    if (create) {
                        store.createReportUser(command.target(), password, role);
                    } else if (change) {
                        store.changeReportUserRole(
                                command.target(), role, java.util.UUID.fromString(command.targetRevision()));
                    } else {
                        store.removeReportUser(command.target());
                    }
                    return new BestieManagement.Result("applied", "Report account operation completed.", Map.of());
                },
                executor);
    }

    private void authorize(final BestieManagement.Owner caller) {
        if (!owner.equals(caller)) {
            throw new SecurityException("Owner management authority required");
        }
    }
}
