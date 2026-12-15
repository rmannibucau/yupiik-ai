/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieConfigValidateCommandTest {
    @TempDir
    Path root;

    @Test
    void checksLoadedRoutesAndPrivateScratchWithoutRepairingOrRereading() throws Exception {
        final var home = directory(root.resolve("bestie"), "rwx------");
        final var scratch =
                directory(directory(home.resolve("tasks"), "rwx------").resolve("my-task"), "rwxrwxr-x");
        final var base = Files.writeString(root.resolve("base.json"), """
                {"provider":{"model":"test-model","baseUrl":"https://example.invalid/v1"}}
                """);
        final var overlay = Files.writeString(home.resolve("configuration.json"), """
                {"bestie":{"tasks":{"my-task":{"modelRef":"$default/test-model","project":"p","executionPolicy":"ep"}},
                "projects":{"p":{"path":"/"}},"executionPolicies":{"ep":{"tools":[]}}}}
                """);
        final var args = List.of(
                "bestie",
                "config",
                "validate",
                "--storageHome",
                root.resolve("ordinary").toString(),
                "--configuration-json",
                base.toString(),
                "--bestie-home",
                home.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        final var output = new ByteArrayOutputStream();
        try (final var out = new PrintStream(output);
                final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Stdout.class, () -> new Stdout(out)))
                        .start();
                final var cli = container.lookup(CliAwaiter.class)) {
            final var failure = assertThrows(
                    IllegalStateException.class, () -> cli.instance().await());
            assertTrue(failure.getMessage().contains("validation failed"));
            assertTrue(output.toString().contains("Task my-task scratch"));
            assertFalse(output.toString().contains("test-model"));
            assertEquals("rwxrwxr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(scratch)));
            Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rwx------"));
            Files.writeString(base, "invalid JSON");
            Files.writeString(overlay, "invalid JSON");
            output.reset();
            assertDoesNotThrow(() -> cli.instance().await(), output::toString);
            assertTrue(output.toString().contains("Bestie configuration is valid"));
            assertFalse(Files.exists(home.resolve("state")));
        }
    }

    private Path directory(final Path path, final String mode) throws Exception {
        Files.createDirectory(path);
        return Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
    }
}
