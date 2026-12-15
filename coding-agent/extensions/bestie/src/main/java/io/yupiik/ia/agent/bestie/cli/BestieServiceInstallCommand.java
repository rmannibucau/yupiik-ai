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
import io.yupiik.ia.agent.bestie.service.ServiceInstaller;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

@DefaultScoped
@Command(
        name = {"bestie", "service", "install"},
        description = "Preview or explicitly install one owned Linux user service; never enable/start.")
public class BestieServiceInstallCommand implements Runnable {
    private final Conf options;
    private final ServiceLifecycle lifecycle;
    private final Stdout stdout;

    public BestieServiceInstallCommand(final Conf options, final ServiceLifecycle lifecycle, final Stdout stdout) {
        this.options = options;
        this.lifecycle = lifecycle;
        this.stdout = stdout;
    }

    @Override
    public void run() {
        final var request = new ServiceInstaller.Request(
                path(options.home()),
                path(options.baseConfiguration()),
                path(options.nativeExecutable()),
                path(options.javaExecutable()),
                path(options.fatJar()),
                null,
                path(options.vaultCredentialEncrypted()));
        try {
            if (!options.apply()) {
                stdout.stream().println(lifecycle.preview(request));
            } else {
                lifecycle.install(request, options.replaceOwned());
                stdout.stream().println("Installed; not enabled or started. Coordinator readiness not asserted.");
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private Path path(final String value) {
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    @RootConfiguration("bestie.service.install")
    public record Conf(
            @Property(documentation = "Exact absolute composed Bestie home.")
            String home,

            @Property(value = "base-configuration", documentation = "Absolute inherited configuration file.")
            String baseConfiguration,

            @Property(
                    value = "native-executable",
                    documentation = "Absolute native executable, exclusive with Java/JAR.")
            String nativeExecutable,

            @Property(value = "java-executable", documentation = "Absolute Java executable.")
            String javaExecutable,

            @Property(value = "fat-jar", documentation = "Absolute Bestie JAR.")
            String fatJar,

            @Property(
                    defaultValue = "false",
                    documentation = "Explicitly write/verify/reload; default is preview only.")
            boolean apply,

            @Property(
                    value = "replace-owned",
                    defaultValue = "false",
                    documentation = "Back up and replace an exactly owned unit.")
            boolean replaceOwned,

            @Property(
                    value = "vault-credential-encrypted",
                    documentation =
                            "Optional absolute private systemd encrypted blob, encrypted with name bestie-vault; never"
                                    + " plaintext.")
            String vaultCredentialEncrypted) {}
}
