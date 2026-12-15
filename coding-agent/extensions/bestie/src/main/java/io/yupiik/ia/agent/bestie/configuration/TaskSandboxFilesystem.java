/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import java.util.LinkedHashSet;
import java.util.List;

/** Owner-granted filesystem roots; task definitions can only narrow these grants. */
@JsonModel
public record TaskSandboxFilesystem(
        @Property(documentation = "Replace global filesystem allows instead of appending. Global denials always apply.")
        Boolean overrideGlobal,

        @Property(documentation = "Additional literal read roots for tasks using this execution policy.")
        List<String> allowRead,

        @Property(documentation = "Additional literal write roots for tasks using this execution policy.")
        List<String> allowWrite,

        @Property(documentation = "Additional read denials for tasks using this execution policy.")
        List<String> denyRead,

        @Property(documentation = "Additional write denials for tasks using this execution policy.")
        List<String> denyWrite) {
    public TaskSandboxFilesystem {
        overrideGlobal = Boolean.TRUE.equals(overrideGlobal);
        allowRead = copy(allowRead);
        allowWrite = copy(allowWrite);
        denyRead = copy(denyRead);
        denyWrite = copy(denyWrite);
    }

    public SandboxConfiguration apply(final SandboxConfiguration global) {
        final var fs = global.filesystem();
        return new SandboxConfiguration(
                global.enabled(),
                global.helper(),
                new SandboxFilesystemConfiguration(
                        union(overrideGlobal ? null : fs.allowRead(), allowRead),
                        union(overrideGlobal ? null : fs.allowWrite(), allowWrite),
                        union(fs.denyRead(), denyRead),
                        union(fs.denyWrite(), denyWrite)),
                global.network(),
                global.trustedIntegrations(),
                global.macOs(),
                global.environment(),
                global.unix());
    }

    private static List<String> copy(final List<String> rules) {
        return rules == null ? List.of() : List.copyOf(rules);
    }

    private static List<String> union(final List<String> global, final List<String> task) {
        final var result = new LinkedHashSet<>(copy(global));
        result.addAll(task);
        return List.copyOf(result);
    }
}
