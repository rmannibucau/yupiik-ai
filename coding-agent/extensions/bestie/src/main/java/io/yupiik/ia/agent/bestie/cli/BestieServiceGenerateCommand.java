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
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.service.ServiceInstaller;
import io.yupiik.ia.agent.core.io.Stdout;
import java.nio.file.Path;

/** Model-free unit preview only. No file installation, manager access or implicit service activation. */
@DefaultScoped
@Command(
        name = {"bestie", "service", "generate"},
        description = "Render Linux user-unit previews as JSON without writing, installing or activating them.")
public class BestieServiceGenerateCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieProductProfile profile;
    private final ServiceInstaller installer;
    private final JsonMapper mapper;

    public BestieServiceGenerateCommand(
            final Conf options,
            final BestieProductProfile profile,
            final ServiceInstaller installer,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.profile = profile;
        this.installer = installer;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        final var bundle = installer.generate(new ServiceInstaller.Request(
                profile.home(),
                profile.baseConfiguration(),
                path(options.nativeExecutable()),
                path(options.javaExecutable()),
                path(options.fatJar()),
                options.learningIntervalSeconds() == null
                                || options.learningIntervalSeconds().isBlank()
                        ? null
                        : Long.valueOf(options.learningIntervalSeconds()),
                path(options.vaultCredentialEncrypted())));
        stdout.stream().println(mapper.toString(bundle));
    }

    private Path path(final String value) {
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    @RootConfiguration("bestie.service.generate")
    public record Conf(
            @Property(
                    value = "native-executable",
                    documentation = "Explicit absolute native executable, mutually exclusive with Java and JAR.")
            String nativeExecutable,

            @Property(
                    value = "java-executable",
                    documentation = "Explicit absolute Java executable, used with fat-jar.")
            String javaExecutable,

            @Property(
                    value = "fat-jar",
                    documentation = "Explicit absolute Bestie Fusion fat JAR, used with java-executable.")
            String fatJar,

            @Property(
                    value = "learning-interval-seconds",
                    documentation = "Optional bounded learning timer interval; omission generates no timer.")
            String learningIntervalSeconds,

            @Property(
                    value = "vault-credential-encrypted",
                    documentation =
                            "Optional absolute private systemd encrypted blob, encrypted with name bestie-vault; never"
                                    + " plaintext.")
            String vaultCredentialEncrypted) {}
}
