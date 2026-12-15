/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieReportViewerConfigurationTest {
    @TempDir
    Path directory;

    @Test
    void browserAliasDoesNotBecomeABindOrDiscoveryAddress() {
        try (final var support = new ArtifactTestSupport(directory)) {
            for (final var host :
                    List.of("localhost", "LOCALHOST", "localhost.", "localhost.invalid", "0.0.0.0", "::")) {
                final var settings = support.mapper()
                        .fromString(
                                BestieConfiguration.class,
                                "{\"reports\":{\"http\":{\"enabled\":true,\"host\":\"" + host + "\",\"port\":0}}}");
                assertThrows(
                        IllegalArgumentException.class, () -> new BestieSettingsValidation().validate(settings), host);
            }
            for (final var host : List.of("127.0.0.1", "::1", "[::1]")) {
                final var settings = support.mapper()
                        .fromString(
                                BestieConfiguration.class,
                                "{\"reports\":{\"http\":{\"enabled\":true,\"host\":\"" + host + "\",\"port\":0}}}");
                assertDoesNotThrow(() -> new BestieSettingsValidation().validate(settings), host);
            }
            final var home = directory.resolve("not-created");
            final var locations = new ViewerLocationAuthority(home);
            assertThrows(IllegalArgumentException.class, () -> locations.publish(URI.create("http://localhost:6062")));
            assertFalse(Files.exists(home), "Reject DNS/alias publication before touching private metadata");
        }
    }

    @Test
    void omittedHttpEnablementRemainsOffAndPortZeroSurvivesRoundTrip() {
        try (final var support = new ArtifactTestSupport(directory)) {
            for (final var document : List.of("{}", "{\"reports\":{}}", "{\"reports\":{\"http\":{}}}")) {
                final var settings = support.mapper().fromString(BestieConfiguration.class, document);
                new BestieSettingsValidation().validate(settings);
                final var http =
                        settings.reports() == null ? null : settings.reports().http();
                assertFalse(http != null && Boolean.TRUE.equals(http.enabled()));
            }
            final var settings = support.mapper()
                    .fromString(
                            BestieConfiguration.class,
                            "{\"reports\":{\"http\":{\"enabled\":true,\"host\":\"127.0.0.1\",\"port\":0}}}");
            final var copy = support.mapper()
                    .fromString(BestieConfiguration.class, support.mapper().toString(settings));
            assertEquals(settings.reports().http(), copy.reports().http());
            assertEquals(0, copy.reports().http().port());
            assertTrue(copy.reports().http().enabled());
        }
    }
}
