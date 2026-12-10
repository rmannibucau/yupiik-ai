/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.ia.agent.bestie.configuration.BestieServiceConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieServiceConfigurationTest {
    @TempDir
    Path home;

    @Test
    void defaultsAreCapturedBeforeOwnerSettingsAndRunnerKeepsEnvironmentAllowlist() throws Exception {
        final var values = new HashMap<>(Map.of("user.home", home.toString()));
        final var producer = new BestieServiceLifecycleProducer();
        producer.capture(
                new ConfigurationRegistration(key -> Optional.ofNullable(values.get(key)), _ -> fail()),
                new ArgsConfigSource(List.of()));
        values.put("user.home", "/owner-forged-home");
        values.put("yca.bestie.service.commandTimeout", "PT59S");
        final var settings = producer.serviceConfiguration();
        final var locations = producer.serviceLocations();
        assertEquals(Duration.ofSeconds(15), settings.commandTimeout());
        assertEquals(Duration.ofSeconds(1), settings.reapTimeout());
        assertEquals(65536, settings.maxOutputBytes());
        assertNull(settings.unitDirectory());
        assertNull(settings.runtimeDirectory());
        assertNull(settings.busAddress());
        assertEquals(home, locations.requiredUserHome());
        final var staged = Files.createDirectories(home.resolve(".config/systemd/user/.bestie-service/verify-test"))
                .resolve("bestie.service");
        Files.writeString(staged, "fixture");
        final var runner = producer.serviceRunner(settings, locations, (argv, environment) -> {
            assertEquals(List.of("/usr/bin/systemd-analyze", "--user", "verify", staged.toString()), argv);
            assertEquals(
                    Map.of("HOME", home.toString(), "LANG", "C", "SYSTEMD_PAGER", "cat", "SYSTEMD_COLORS", "0"),
                    environment);
            throw new IOException("transport reached");
        });
        assertEquals(
                "transport reached",
                assertThrows(
                                IOException.class,
                                () -> runner.run(List.of("systemd-analyze", "--user", "verify", staged.toString())))
                        .getMessage());
    }

    @Test
    void launcherOverridesAllSixServiceFieldsWithoutStartingTransport() {
        final var producer = new BestieServiceLifecycleProducer();
        producer.capture(
                new ConfigurationRegistration(
                        key -> key.equals("user.home") ? Optional.of(home.toString()) : Optional.empty(), _ -> fail()),
                new ArgsConfigSource(List.of(
                        "--bestie-service-commandTimeout", "PT4S",
                        "--bestie-service-reapTimeout", "PT0.5S",
                        "--bestie-service-maxOutputBytes", "42",
                        "--bestie-service-runtimeDirectory",
                                home.resolve("runtime").toString(),
                        "--bestie-service-busAddress", "unix:path=/trusted/bus",
                        "--bestie-service-unitDirectory", home.resolve("units").toString())));
        final var settings = producer.serviceConfiguration();
        assertEquals(
                new BestieServiceConfiguration(
                        Duration.ofSeconds(4),
                        Duration.ofMillis(500),
                        42,
                        home.resolve("runtime"),
                        "unix:path=/trusted/bus",
                        home.resolve("units")),
                settings);
        assertDoesNotThrow(() -> producer.serviceRunner(settings, producer.serviceLocations(), (_, _) -> {
            throw new AssertionError("Construction must not launch a manager");
        }));
    }

    @Test
    void unsafePathsMissingHomeAndInvalidBoundsRemainRejected() {
        for (final var key : List.of("yca.bestie.service.unitDirectory", "yca.bestie.service.runtimeDirectory")) {
            for (final var value : List.of("relative", "/tmp/../unsafe", "/tmp/control\n")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> BestieServiceConfiguration.resolve(
                                name -> Optional.ofNullable(Map.of(key, value).get(name))));
            }
        }
        final var settings = BestieServiceConfiguration.resolve(_ -> Optional.empty());
        final var producer = new BestieServiceLifecycleProducer();
        assertThrows(
                IllegalArgumentException.class,
                () -> producer.serviceRunner(settings, new BestieServiceConfiguration.Locations(null), (_, _) -> null));
        assertThrows(
                IllegalArgumentException.class,
                () -> producer.serviceRunner(
                        new BestieServiceConfiguration(
                                Duration.ZERO, settings.reapTimeout(), settings.maxOutputBytes(), null, null, null),
                        new BestieServiceConfiguration.Locations(home),
                        (_, _) -> null));
        assertThrows(
                IllegalArgumentException.class,
                () -> producer.serviceRunner(
                        new BestieServiceConfiguration(
                                settings.commandTimeout(),
                                settings.reapTimeout(),
                                settings.maxOutputBytes(),
                                null,
                                "bad\naddress",
                                null),
                        new BestieServiceConfiguration.Locations(home),
                        (_, _) -> null));
    }
}
