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

/** User-requested missing-blob repair, never journal rollback or execution replay. */
@DefaultScoped
@Command(
        name = {"bestie", "backup", "repair"},
        description =
                "Explicitly restore missing committed references using current authority; never roll back the journal.")
public class BestieBackupRepairCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieBackupOperations backups;

    public BestieBackupRepairCommand(final Conf options, final BestieBackupOperations backups, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.backups = backups;
    }

    @Override
    public void run() {
        stdout.stream().println(backups.repair(options.expectedRevision(), options.backupDigest()));
    }

    @RootConfiguration("bestie.backup.repair")
    public record Conf(
            @Property(defaultValue = "-1", documentation = "Current journal revision; never a backup's older revision.")
            long expectedRevision,

            @Property(documentation = "Committed backup digest from list; not an external file or journal generation.")
            String backupDigest) {}
}
