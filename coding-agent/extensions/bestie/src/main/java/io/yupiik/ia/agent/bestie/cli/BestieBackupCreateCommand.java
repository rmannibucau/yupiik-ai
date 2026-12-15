/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;
import java.time.Instant;
import java.util.List;

/** Explicit private-home-owner operation, not an export to an arbitrary target. */
@DefaultScoped
@Command(
        name = {"bestie", "backup", "create"},
        description = "Create a bounded journal-owned content backup; no reports, paths or activation.")
public class BestieBackupCreateCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieBackupOperations backups;

    public BestieBackupCreateCommand(final Conf options, final BestieBackupOperations backups, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.backups = backups;
    }

    @Override
    public void run() {
        if (options.createdAt() == null || options.createdAt().isBlank()) {
            throw new IllegalArgumentException("backup create requires --created-at; preserve it on retry");
        }
        stdout.stream()
                .println(backups.create(
                        options.transactionId(),
                        options.expectedRevision(),
                        options.backupId(),
                        options.sourceTransactions(),
                        Instant.parse(options.createdAt())));
    }

    @RootConfiguration("bestie.backup.create")
    public record Conf(
            @Property(documentation = "Stable transaction identity; preserve all arguments on retry.")
            String transactionId,

            @Property(defaultValue = "-1", documentation = "Current journal revision; no automatic CAS retry.")
            long expectedRevision,

            @Property(documentation = "Opaque backup identity, never a target path.")
            String backupId,

            @Property(documentation = "Selected current PUT transaction identities, at most 128; not digests or paths.")
            List<String> sourceTransactions,

            @Property(
                    documentation =
                            "Stable ISO-8601 creation instant; preserve on retry, no later than the current clock.")
            String createdAt) {}
}
