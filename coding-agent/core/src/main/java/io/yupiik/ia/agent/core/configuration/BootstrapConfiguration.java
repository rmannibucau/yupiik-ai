package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

/** Trusted pre-load settings, deliberately not part of the project JSON schema. */
@RootConfiguration("yca")
public record BootstrapConfiguration(
        @Property(
                value = "configuration.json",
                documentation =
                        "Path to the user-level JSON configuration file or a directory with `configuration.json` and/or `*.sorted.yca.json` fragments. "
                                + "Unset looks for `configuration.json` under `yca.storage.home` "
                                + "(default `~/.yupiik/coding-agent`). Set only through trusted CLI, environment, or system configuration.")
        String configurationFile,

        @Property(
                value = "configuration.project.enabled",
                defaultValue = "true",
                documentation =
                        "Load `.yca/configuration.json` from the project. On by default. Turn it off through trusted CLI, environment, "
                                + "or system configuration to ignore project-controlled settings.")
        boolean projectEnabled,

        @Property(
                value = "storage.home",
                documentation =
                        "Directory used at startup to locate the user-level configuration file. Defaults to `~/.yupiik/coding-agent` "
                                + "and expands a leading `~/`. Set only through trusted CLI, environment, or system configuration. This lookup is "
                                + "separate from `yca.storageHome`.")
        String storageHome) {}
