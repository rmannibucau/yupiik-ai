/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;

/** Lists committed backup references only; not a promise of repairability or unexpired content. */
@DefaultScoped
@Command(
        name = {"bestie", "backup", "list"},
        description = "List committed controlled backups without models, expiry cleanup or activation.")
public class BestieBackupListCommand implements Runnable {
    private final Stdout stdout;
    private final BestieBackupOperations backups;

    public BestieBackupListCommand(final Conf options, final BestieBackupOperations backups, final Stdout stdout) {
        this.stdout = stdout;
        this.backups = backups;
    }

    @Override
    public void run() {
        stdout.stream().println(backups.list());
    }

    @RootConfiguration("bestie.backup.list")
    public record Conf() {}
}
