/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.tui.TuiUiContribution;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Composition for model-free monitoring. It does not enable foreground commands or a coordinator. */
@ApplicationScoped
public class BestieActivityViews {
    @Bean
    @DefaultScoped
    public BestieActivity activity(final BestieProductProfile profile, final BestieRuns runs) {
        return new BestieActivity(profile.home(), Clock.systemUTC(), runs::activity);
    }

    @Bean
    @DefaultScoped
    public TuiUiContribution terminal(final BestieActivity activity) {
        return new TuiUiContribution() {
            @Override
            public String title() {
                return "Bestie";
            }

            @Override
            public String welcome() {
                return "Your personal AI agent - Friendly. Capable. Autonomous.";
            }

            @Override
            public List<Page> pages() {
                return List.of(new Page(
                        "activity",
                        "Activity and storage monitoring",
                        environment -> CompletableFuture.completedFuture(
                                ShellOutcome.transcript(markdown(activity.snapshot())))));
            }
        };
    }

    public String markdown(final BestieActivity.Snapshot snapshot) {
        final var work = snapshot.work();
        final var text = new StringBuilder("# Activity and storage monitoring\n\n");
        text.append("Sample: ").append(snapshot.sampledAt()).append("\n\n");
        text.append("Work status: ").append(work.status()).append(". Unknown counts are not zero.\n\n");
        if ("last-recorded".equals(work.status())) {
            text.append("These are last-committed counts, not controller liveness or termination evidence.\n\n");
        }
        text.append("| Active | Queued | Waiting | Blocked | Uncertain |\n| --- | --- | --- | --- | --- |\n| ")
                .append(count(work.active()))
                .append(" | ")
                .append(count(work.queued()))
                .append(" | ")
                .append(count(work.waiting()))
                .append(" | ")
                .append(count(work.blocked()))
                .append(" | ")
                .append(count(work.uncertain()))
                .append(" |\n\n");
        text.append("JVM heap used: ")
                .append(snapshot.heap().usedBytes())
                .append(" bytes; maximum: ")
                .append(snapshot.heap().maxBytes())
                .append(" bytes.\n\n");
        text.append("Filesystem available: ")
                .append(count(snapshot.availableStorageBytes()))
                .append(" bytes.\n\n");
        text.append("Storage status: ")
                .append(snapshot.storageStatus())
                .append(". Counts are bounded observations.\n\n");
        text.append("| Bestie-owned category | Observed bytes | Files | Status |\n| --- | --- | --- | --- |\n");
        for (final var storage : snapshot.storage()) {
            text.append("| ")
                    .append(storage.category())
                    .append(" | ")
                    .append(storage.observedBytes())
                    .append(" | ")
                    .append(storage.observedFiles())
                    .append(" | ")
                    .append(storage.status())
                    .append(" |\n");
        }
        text.append("\nImported ordinary YCA sources are read-only and excluded from this storage scan.\n");
        return text.toString();
    }

    private static String count(final Long value) {
        return value == null ? "unknown" : value.toString();
    }
}
