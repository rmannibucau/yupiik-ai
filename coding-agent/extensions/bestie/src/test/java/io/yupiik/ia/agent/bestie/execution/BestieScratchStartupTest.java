/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieScratchStartupTest {
    @TempDir
    Path directory;

    @Test
    void bindsTheDefaultWithoutTouchingTheRealScratchTree() {
        try (final var container = start(Map.of(), false);
                final var configuration = container.lookup(BestieConfiguration.class)) {
            assertEquals(
                    "/tmp/yca-work-bestie", configuration.instance().execution().tempRoot());
        }
    }

    @Test
    void surefireScratchStaysInsideTheBuildDirectory() throws Exception {
        final var configuredRoot = System.getProperty("yca.bestie.execution.tempRoot");
        assertTrue(configuredRoot != null && !configuredRoot.isBlank(), "Surefire must isolate Bestie scratch");
        final var root = Path.of(configuredRoot).toAbsolutePath().normalize();
        assertEquals("bestie-work-dir-test", root.getFileName().toString());
        assertEquals("target", root.getParent().getFileName().toString());
        final var ordinaryRoot = Path.of(System.getProperty("java.io.tmpdir")).resolve("yca-work");
        if (root.startsWith(ordinaryRoot)) {
            // A checkout inside ordinary agent scratch must fail closed even under Surefire.
            final var failure = assertThrows(IllegalArgumentException.class, () -> {
                try (final var container = start(Map.of("yca.bestie.execution.tempRoot", root.toString()), true)) {
                    throw new AssertionError("Startup unexpectedly succeeded: " + container);
                }
            });
            assertTrue(failure.getMessage().contains("separate from " + ordinaryRoot));
            return;
        }
        assumeTrue(Files.getFileStore(root.getParent()).supportsFileAttributeView("posix"));
        try (final var container = start(Map.of("yca.bestie.execution.tempRoot", root.toString()), true);
                final var scratch = container.lookup(BestieScratch.class)) {
            final var scope = scratch.instance().createScope();
            assertEquals(root, scope.getParent());
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(scope));
        }
    }

    @Test
    void startupCreatesConfiguredRootWithoutLookingUpASandbox() throws Exception {
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        final var root = directory.toRealPath().resolve("startup-root");
        assertFalse(Files.exists(root));
        try (final var container = start(Map.of("yca.bestie.execution.tempRoot", root.toString()), true);
                final var configuration = container.lookup(BestieConfiguration.class)) {
            assertEquals(root.toString(), configuration.instance().execution().tempRoot());
            assertTrue(Files.isDirectory(root));
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(root));
        }
    }

    @Test
    void unsafeRootFailsStartupInsteadOfFallingBack() throws Exception {
        final var root = Files.writeString(directory.resolve("file"), "not a directory");
        assertThrows(RuntimeException.class, () -> {
            try (final var container = start(Map.of("yca.bestie.execution.tempRoot", root.toString()), true)) {
                throw new AssertionError("Startup unexpectedly succeeded: " + container);
            }
        });
        assertEquals("not a directory", Files.readString(root));
    }

    private RuntimeContainer start(final Map<String, String> values, final boolean scratchListener) {
        if (scratchListener) {
            final var args = new ArrayList<>(List.of(
                    "bestie",
                    "configuration",
                    "--storageHome",
                    directory.resolve("coding").toString()));
            values.forEach((key, value) -> {
                args.add("--" + key);
                args.add(value);
            });
            return ConfiguringContainer.of()
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                    .start();
        }
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, Configuration.class, () -> key -> Optional.ofNullable(values.get(key))))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (container, bean) -> bean instanceof ProvidedInstanceBean<?>
                                || bean.type() == BestieConfiguration.class
                                || bean.type() == BestieScratch.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (container, listener) -> scratchListener;
                    }
                })
                .start();
    }
}
