/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.location.BestieViewerLifecycle;
import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportsServeCommandTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @TempDir
    private Path directory;

    @Test
    void explicitCliStartPublishesReadyLocationAndCloseRemovesOnlyItsRegistration() throws Exception {
        final var home = directory.resolve("bestie");
        Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(
                directory.resolve("base.json"), "{\"bestie\":{\"reports\":{\"http\":{\"enabled\":true,\"port\":0}}}}");
        final var locations = new ViewerLocationAuthority(home);
        final var commandReference = new AtomicReference<BestieReportsServeCommand>();
        final var verified = new AtomicBoolean();
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport();
                final var output = new PrintStream(OutputStream.nullOutputStream()) {
                    @Override
                    public void println(final String line) {
                        if (line.startsWith("Single-use viewer pairing credential")) {
                            try {
                                final var location = locations.location("probe");
                                assertEquals("ready", location.servingStatus());
                                final var actual = URI.create(location.viewerUrl());
                                assertEquals("127.0.0.1", actual.getHost());
                                assertTrue(actual.getPort() > 0, "Read the port assigned to the actual listener");
                                verified.set(true);
                            } finally {
                                commandReference.get().close();
                            }
                        }
                    }
                };
                final var command = command(support, configurations, "http://127.0.0.1:1", new Stdout(output))) {
            commandReference.set(command);
            assertEquals("readiness-unknown", locations.location("probe").servingStatus());
            command.run();
            assertTrue(verified.get());
            assertEquals("readiness-unknown", locations.location("probe").servingStatus());
            assertTrue(Files.notExists(home.resolve("viewer-control/location")));
        }
    }

    @Test
    void disabledConfigurationCannotBecomeAListenerMerelyByResolvingTheCommand() {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var before = support.journal().snapshot();
            try (final var command = command(support, configurations, "http://127.0.0.1:6061", streams.stdout())) {
                final var failure = assertThrows(IllegalStateException.class, command::run);
                assertTrue(failure.getMessage().contains("disabled"));
                assertEquals(before, support.journal().snapshot());
                assertThrows(IllegalStateException.class, command::run);
            }
        }
    }

    @Test
    void suppliedOriginIsExactLoopbackAuthorityNotCredentialsOrAnArbitraryUrl() {
        try (final var support = new ArtifactTestSupport(directory);
                final var configurations = new BestieConfigurationTestSupport()) {
            final var before = support.journal().snapshot();
            for (final var origin : List.of(
                    "http://example.invalid:6061",
                    "http://127.0.0.1:6061/",
                    "http://127.0.0.1:6061/?token=secret",
                    "http://owner@127.0.0.1:6061",
                    "http://127.0.0.1:0",
                    "https://127.0.0.1:6061",
                    "http://localhost:6061")) {
                try (final var command = command(support, configurations, origin, streams.stdout())) {
                    assertThrows(IllegalArgumentException.class, command::run, origin);
                }
            }
            assertEquals(before, support.journal().snapshot());
        }
    }

    private BestieReportsServeCommand command(
            final ArtifactTestSupport support,
            final BestieConfigurationTestSupport configurations,
            final String managementOrigin,
            final Stdout stdout) {
        final var profile = new BestieProductProfile(
                directory.resolve("ordinary"),
                directory.resolve("base.json"),
                directory.resolve("bestie"),
                directory.resolve("overlay.json"));
        return new BestieReportsServeCommand(
                new BestieReportsServeCommand.Conf(managementOrigin),
                new BestieViewerLifecycle(
                        configurations.service(profile),
                        support.reports(directory.resolve("reports"), ArtifactTestSupport.budget()),
                        support.mapper(),
                        new BestieManagement.Owner("owner"),
                        new BestieUiResources(new ClassLoader() {
                            @Override
                            public InputStream getResourceAsStream(final String name) {
                                return name.startsWith("META-INF/bestie/ui/")
                                        ? new ByteArrayInputStream(
                                                "<!doctype html><title>Viewer</title>".getBytes(StandardCharsets.UTF_8))
                                        : null;
                            }
                        }),
                        support.clock(),
                        new ViewerLocationAuthority(profile.home()),
                        null,
                        null),
                stdout);
    }
}
