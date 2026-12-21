/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.cli.BestieServiceControlCommand;
import io.yupiik.ia.agent.bestie.cli.BestieServiceInstallCommand;
import io.yupiik.ia.agent.bestie.cli.BestieServiceRemoveCommand;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceLifecycleTest {
    @TempDir
    Path temporary;

    @Test
    void failedPassiveObserverCannotChangeInspectionActivationOrDrainCleanup() throws Exception {
        final var f = fixture();
        final var inspections = new ArrayList<ServiceLifecycle.Inspection>();
        final var probes = new AtomicInteger();
        final var api = new ServiceLifecycle(
                f.units,
                f.home,
                new ServiceInstaller(),
                f::run,
                f::drain,
                () -> {
                    probes.incrementAndGet();
                    return new ServiceLifecycle.Health(true, false, "explicit-probe");
                },
                inspection -> {
                    inspections.add(inspection);
                    throw new IllegalStateException("observer unavailable");
                });
        assertFalse(api.inspect().installed());
        assertFalse(api.status().installed());
        assertEquals(0, probes.get());
        assertTrue(f.commands.isEmpty());
        api.install(f.request, false);
        final var status = api.status();
        assertEquals(status, inspections.getLast());
        assertTrue(status.coordinator().ready());
        assertEquals(1, probes.get(), "Exactly the existing explicit status probe");
        api.enable();
        assertTrue(api.start().ready());
        assertEquals(2, probes.get());
        api.remove();
        assertEquals(1, f.drains);
        assertEquals(1, f.closed);
        assertFalse(api.inspect().installed());
        assertEquals(2, probes.get());
    }

    @Test
    void previewInspectAndCliDryRunsNeverActivateOrDrain() throws Exception {
        final var fixture = fixture();
        assertEquals(1, fixture.api.preview(fixture.request).files().size());
        assertFalse(fixture.api.inspect().installed());
        try (final var stream = new PrintStream(new ByteArrayOutputStream())) {
            final var out = new Stdout(stream);
            new BestieServiceInstallCommand(
                            new BestieServiceInstallCommand.Conf(
                                    fixture.home.toString(),
                                    fixture.request.baseConfiguration().toString(),
                                    fixture.request.nativeExecutable().toString(),
                                    null,
                                    null,
                                    false,
                                    false,
                                    null),
                            fixture.api,
                            out)
                    .run();
            for (final var action : List.of("inspect", "status", "start", "stop", "enable", "disable", "resume")) {
                new BestieServiceControlCommand(
                                new BestieServiceControlCommand.Conf(
                                        BestieServiceControlCommand.Operation.valueOf(action), false),
                                fixture.api,
                                out)
                        .run();
            }
            new BestieServiceRemoveCommand(new BestieServiceRemoveCommand.Conf(false), fixture.api, out).run();
        }
        assertTrue(fixture.commands.isEmpty());
        assertEquals(0, fixture.drains);
        assertFalse(Files.exists(fixture.units));
    }

    @Test
    void serviceStatusKeepsHumanDefaultAndOffersOneMachineRecord() throws IOException {
        final var f = fixture();
        final var bytes = new ByteArrayOutputStream();
        try (final var stream = new PrintStream(bytes)) {
            final var out = new Stdout(stream);
            final var status = BestieServiceControlCommand.Operation.status;
            final var machine = new BestieServiceControlCommand(
                    new BestieServiceControlCommand.Conf(status, false, true), f.api, out);
            machine.run();
            assertEquals(
                    "bestie-service-status-v1 installed=false enabled=unknown active=unknown ready=false degraded=true"
                            + System.lineSeparator(),
                    bytes.toString());
            assertTrue(f.commands.isEmpty());

            f.api.install(f.request, false);
            f.commands.clear();
            bytes.reset();
            new BestieServiceControlCommand(new BestieServiceControlCommand.Conf(status, false), f.api, out).run();
            assertEquals(
                    "Inspection[installed=true, enabled=enabled, active=active, coordinator=Health[ready=true, "
                            + "degraded=false, detail=live authenticated owner probe]]" + System.lineSeparator(),
                    bytes.toString());
            bytes.reset();
            machine.run();
            assertEquals(
                    "bestie-service-status-v1 installed=true enabled=enabled active=active ready=true degraded=false"
                            + System.lineSeparator(),
                    bytes.toString());
            assertEquals(
                    List.of("is-enabled", "is-active", "is-enabled", "is-active"),
                    f.commands.stream().map(argv -> argv.get(2)).toList());

            bytes.reset();
            f.throwCommand = "is-active";
            assertThrows(UncheckedIOException.class, machine::run);
            assertEquals(0, bytes.size());
            f.commands.clear();
            for (final var action : BestieServiceControlCommand.Operation.values()) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new BestieServiceControlCommand(
                                        new BestieServiceControlCommand.Conf(action, true, true), f.api, out)
                                .run());
            }
            assertTrue(f.commands.isEmpty());
            assertEquals(0, f.drains);
        }
    }

    @Test
    void resumeRequiresOwnedInactiveUnitAndNeverStartsIt() throws Exception {
        final var f = fixture();
        final var resumed = new AtomicInteger();
        final var managerState = new AtomicReference<>(new ServiceLifecycle.CommandResult(0, "active\n"));
        final var api = new ServiceLifecycle(
                f.units,
                f.home,
                new ServiceInstaller(),
                argv -> {
                    final var result = f.run(argv);
                    return argv.contains("is-active") ? managerState.get() : result;
                },
                f::drain,
                () -> new ServiceLifecycle.Health(false, true, "not probed"),
                ignored -> {},
                resumed::incrementAndGet);
        assertThrows(IOException.class, api::resume);
        assertTrue(f.commands.isEmpty());
        api.install(f.request, false);
        assertThrows(IOException.class, api::resume);
        managerState.set(new ServiceLifecycle.CommandResult(4, "unknown\n"));
        assertThrows(IOException.class, api::resume);
        assertEquals(0, resumed.get());
        managerState.set(new ServiceLifecycle.CommandResult(3, "inactive\n"));
        f.commands.clear();
        api.resume();
        assertEquals(1, resumed.get());
        assertEquals(List.of(List.of("systemctl", "--user", "is-active", "bestie.service")), f.commands);
        assertEquals(0, f.drains);
    }

    @Test
    void installStatusExplicitActivationAndRemovalPreserveData() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        assertEquals(
                List.of("systemd-analyze", "systemctl"),
                f.commands.stream().map(List::getFirst).toList());
        assertTrue(f.api.inspect().installed());
        assertFalse(f.api.inspect().coordinator().ready());
        assertEquals("enabled", f.api.status().enabled());
        assertEquals("active", f.api.status().active());
        assertFalse(f.commands.stream().anyMatch(command -> command.contains("start") || command.contains("enable")));
        f.api.enable();
        assertEquals(List.of("systemctl", "--user", "enable", "bestie.service"), f.commands.getLast());
        assertTrue(f.api.start().ready());
        assertEquals(List.of("systemctl", "--user", "start", "bestie.service"), f.commands.getLast());
        f.commands.clear();
        f.api.remove();
        assertEquals(
                List.of(
                        List.of("systemctl", "--user", "stop", "bestie.service"),
                        List.of("systemctl", "--user", "disable", "bestie.service"),
                        List.of("systemctl", "--user", "daemon-reload")),
                f.commands);
        assertEquals(1, f.drains);
        assertEquals(1, f.closed);
        assertFalse(f.api.inspect().installed());
        assertEquals("workspace", Files.readString(f.home.resolve("workspace")));
        assertEquals("{}", Files.readString(f.home.resolve("configuration.json")));
    }

    @Test
    void independentInstancesSerializeMutationsBeforeTakingTheOsLock() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        final var verifying = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var entered = new CountDownLatch(1);
        final ServiceLifecycle.CommandRunner blocking = argv -> {
            if (argv.contains("verify")) {
                verifying.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Fixture validation was not released");
                    }
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            return f.run(argv);
        };
        final var first = new ServiceLifecycle(
                f.units,
                f.home,
                new ServiceInstaller(),
                blocking,
                f::drain,
                () -> new ServiceLifecycle.Health(false, true, "fixture"));
        final var second = new ServiceLifecycle(
                f.units,
                f.home,
                new ServiceInstaller(),
                f::run,
                f::drain,
                () -> new ServiceLifecycle.Health(false, true, "fixture"));
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var install = executor.submit(() -> {
                first.install(f.request, true);
                return null;
            });
            try {
                assertTrue(verifying.await(5, TimeUnit.SECONDS));
                final var enable = executor.submit(() -> {
                    entered.countDown();
                    second.enable();
                    return null;
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> enable.get(100, TimeUnit.MILLISECONDS));
                release.countDown();
                install.get(10, TimeUnit.SECONDS);
                enable.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertTrue(f.api.inspect().installed());
        assertEquals(List.of("systemctl", "--user", "enable", "bestie.service"), f.commands.getLast());
        try (final var paths = Files.list(f.units.resolve(".bestie-service"))) {
            final var backups = paths.filter(
                            path -> path.getFileName().toString().startsWith("backup-"))
                    .toList();
            assertEquals(1, backups.size());
            assertEquals(
                    PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(backups.getFirst()));
        }
    }

    @Test
    void everyMissingDrainFactRefusesStopAndRemovalEvenWithActiveTerminalStatuses() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        for (var missing = 0; missing < 6; missing++) {
            final var facts = new boolean[] {true, true, true, true, true, true};
            facts[missing] = false;
            f.evidence = new ServiceLifecycle.DrainEvidence(facts[0], facts[1], facts[2], facts[3], facts[4], facts[5]);
            f.commands.clear();
            assertThrows(IOException.class, f.api::remove);
            assertThrows(IOException.class, f.api::stop);
            assertTrue(f.commands.isEmpty());
            assertTrue(f.api.inspect().installed());
        }
        assertEquals(12, f.closed);
    }

    @Test
    void evidenceMustRemainCurrentAfterManagerStop() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        f.commands.clear();
        f.loseFenceOnStop = true;
        assertThrows(IOException.class, f.api::remove);
        assertEquals(List.of(List.of("systemctl", "--user", "stop", "bestie.service")), f.commands);
        assertTrue(f.api.inspect().installed());
    }

    @Test
    void revokedFenceAtDeletionBoundaryRetainsInstallationAndUserState() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        f.commands.clear();
        f.revokeOnObservation = 4;
        assertThrows(IOException.class, f.api::remove);
        assertEquals(4, f.observations);
        assertEquals(
                List.of(
                        List.of("systemctl", "--user", "stop", "bestie.service"),
                        List.of("systemctl", "--user", "disable", "bestie.service")),
                f.commands);
        assertTrue(f.api.inspect().installed());
        assertEquals("workspace", Files.readString(f.home.resolve("workspace")));
        assertEquals("{}", Files.readString(f.home.resolve("configuration.json")));
        assertEquals(1, f.closed);
    }

    @Test
    void validationAndReloadErrorsRollbackWithoutActivation() throws Exception {
        final var f = fixture();
        f.failure = "verify";
        assertThrows(IOException.class, () -> f.api.install(f.request, false));
        assertFalse(f.api.inspect().installed());
        f.failure = "daemon-reload";
        final var failure = assertThrows(IOException.class, () -> f.api.install(f.request, false));
        assertEquals(1, failure.getSuppressed().length);
        assertFalse(f.api.inspect().installed());
        f.failure = null;
        f.api.install(f.request, false);
        final var original = Files.readString(f.units.resolve("bestie.service"));
        f.failure = "daemon-reload";
        assertThrows(IOException.class, () -> f.api.install(f.request, true));
        assertEquals(original, Files.readString(f.units.resolve("bestie.service")));
        assertTrue(f.api.inspect().installed());
        assertFalse(f.commands.stream().anyMatch(command -> command.contains("start") || command.contains("enable")));
        try (final var backups = Files.list(f.units.resolve(".bestie-service"))) {
            assertTrue(backups.anyMatch(path -> path.getFileName().toString().startsWith("backup-")));
        }
    }

    @Test
    void removalErrorsKeepRecoverableUnitAndNeverReenableOrRestart() throws Exception {
        final var f = fixture();
        f.api.install(f.request, false);
        for (final var command : List.of("stop", "disable", "daemon-reload")) {
            f.failure = command;
            f.commands.clear();
            assertThrows(IOException.class, f.api::remove);
            assertTrue(f.api.inspect().installed());
            assertFalse(f.commands.stream().anyMatch(argv -> argv.contains("start") || argv.contains("enable")));
        }
    }

    @Test
    void rejectUnrelatedModifiedUnitsSymlinksInvalidPathsAndUnitInjection() throws Exception {
        final var f = fixture();
        Files.createDirectories(f.units);
        Files.setPosixFilePermissions(f.units, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(f.units.resolve("bestie.service"), "unrelated");
        assertThrows(IOException.class, () -> f.api.install(f.request, true));
        assertEquals("unrelated", Files.readString(f.units.resolve("bestie.service")));
        Files.delete(f.units.resolve("bestie.service"));
        f.api.install(f.request, false);
        Files.writeString(f.units.resolve("bestie.service"), "modified");
        assertThrows(IOException.class, f.api::remove);
        assertEquals(0, f.drains);
        Files.delete(f.units.resolve("bestie.service"));
        Files.createSymbolicLink(f.units.resolve("bestie.service"), f.home.resolve("workspace"));
        assertThrows(IllegalArgumentException.class, f.api::inspect);
        assertThrows(
                IllegalArgumentException.class,
                () -> new ServiceLifecycle(
                        Path.of("relative"),
                        f.home,
                        new ServiceInstaller(),
                        f::run,
                        f::drain,
                        () -> new ServiceLifecycle.Health(false, true, "unknown")));
        final var injection = Files.writeString(temporary.resolve("evil\n[Service]\nExecStart=bad"), "never executed");
        assertTrue(injection.toFile().setExecutable(true));
        assertThrows(
                RuntimeException.class,
                () -> f.api.preview(new ServiceInstaller.Request(
                        f.home, f.request.baseConfiguration(), injection, null, null, null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> f.api.preview(new ServiceInstaller.Request(
                        f.home, f.request.baseConfiguration(), f.request.nativeExecutable(), null, null, 3600L, null)));
    }

    private Fixture fixture() throws IOException {
        return new Fixture();
    }

    @Test
    void runnerExceptionsAndNullEvidenceFailClosed() throws Exception {
        final var f = fixture();
        f.throwCommand = "verify";
        assertThrows(IOException.class, () -> f.api.install(f.request, false));
        assertFalse(f.api.inspect().installed());
        f.throwCommand = null;
        f.api.install(f.request, false);
        f.throwCommand = "stop";
        assertThrows(IOException.class, f.api::remove);
        assertTrue(f.api.inspect().installed());
        f.throwCommand = null;
        f.evidence = null;
        f.commands.clear();
        assertThrows(IOException.class, f.api::remove);
        assertTrue(f.commands.isEmpty());
        assertTrue(f.api.inspect().installed());
    }

    @Test
    void explicitCliAdaptersDelegateAndRejectActionInjection() throws Exception {
        final var f = fixture();
        try (final var stream = new PrintStream(new ByteArrayOutputStream())) {
            final var out = new Stdout(stream);
            new BestieServiceInstallCommand(
                            new BestieServiceInstallCommand.Conf(
                                    f.home.toString(),
                                    f.request.baseConfiguration().toString(),
                                    f.request.nativeExecutable().toString(),
                                    null,
                                    null,
                                    true,
                                    false,
                                    null),
                            f.api,
                            out)
                    .run();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieServiceControlCommand(
                                    new BestieServiceControlCommand.Conf(
                                            BestieServiceControlCommand.Operation.valueOf("start; evil.service"), true),
                                    f.api,
                                    out)
                            .run());
            assertThrows(IOException.class, () -> f.api.install(f.request, false));
            new BestieServiceControlCommand(
                            new BestieServiceControlCommand.Conf(BestieServiceControlCommand.Operation.stop, true),
                            f.api,
                            out)
                    .run();
            assertTrue(f.api.inspect().installed());
            new BestieServiceControlCommand(
                            new BestieServiceControlCommand.Conf(BestieServiceControlCommand.Operation.disable, true),
                            f.api,
                            out)
                    .run();
            new BestieServiceRemoveCommand(new BestieServiceRemoveCommand.Conf(true), f.api, out).run();
            assertFalse(f.api.inspect().installed());
        }
    }

    @Test
    void javaPreviewEscapesArgumentsAndRejectsUnsafeDestination() throws Exception {
        final var f = fixture();
        final var jar = Files.writeString(temporary.resolve("bestie %$ jar.jar"), "fixture");
        final var unit = f.api.preview(new ServiceInstaller.Request(
                        f.home, f.request.baseConfiguration(), null, f.request.nativeExecutable(), jar, null, null))
                .files()
                .get("bestie.service");
        assertTrue(unit.contains("-Dyca.bestie.home="));
        assertTrue(unit.contains("bestie %%$$ jar.jar"));
        assertTrue(unit.contains("\"-jar\""));
        assertTrue(f.commands.isEmpty());
        Files.createSymbolicLink(f.units, f.home);
        assertThrows(IllegalArgumentException.class, () -> f.api.install(f.request, false));
        assertEquals("workspace", Files.readString(f.home.resolve("workspace")));
    }

    private final class Fixture {
        private final Path home = Files.createDirectory(temporary.resolve("home"));
        private final Path units = temporary.resolve("user-units");
        private final List<List<String>> commands = new ArrayList<>();
        private final ServiceInstaller.Request request;
        private final ServiceLifecycle api;
        private String failure;
        private String throwCommand;
        private int drains;
        private int closed;
        private boolean loseFenceOnStop;
        private int observations;
        private int revokeOnObservation;
        private ServiceLifecycle.DrainEvidence evidence =
                new ServiceLifecycle.DrainEvidence(true, true, true, true, true, true);

        private Fixture() throws IOException {
            Files.writeString(home.resolve("configuration.json"), "{}");
            Files.writeString(home.resolve("workspace"), "workspace");
            final var base = Files.writeString(temporary.resolve("base.json"), "{}");
            final var executable = Files.writeString(temporary.resolve("launcher %$\""), "fixture, never executed");
            assertTrue(executable.toFile().setExecutable(true, true));
            request = new ServiceInstaller.Request(home, base, executable, null, null, null, null);
            api = new ServiceLifecycle(
                    units,
                    home,
                    new ServiceInstaller(),
                    this::run,
                    this::drain,
                    () -> new ServiceLifecycle.Health(true, false, "live authenticated owner probe"));
        }

        private ServiceLifecycle.CommandResult run(final List<String> argv) throws IOException {
            commands.add(List.copyOf(argv));
            if (throwCommand != null && argv.contains(throwCommand)) {
                throw new IOException("fixture command transport failed");
            }
            if (argv.contains("stop") && loseFenceOnStop) {
                evidence = new ServiceLifecycle.DrainEvidence(false, true, true, true, true, true);
            }
            if (failure != null && argv.contains(failure)) {
                return new ServiceLifecycle.CommandResult(1, "secret output must not be echoed");
            }
            return new ServiceLifecycle.CommandResult(
                    0, argv.contains("is-enabled") ? "enabled\n" : argv.contains("is-active") ? "active\n" : "");
        }

        private ServiceLifecycle.DrainLease drain(final Path requestedHome) {
            assertEquals(home, requestedHome);
            drains++;
            return new ServiceLifecycle.DrainLease() {
                @Override
                public ServiceLifecycle.DrainEvidence currentEvidence() {
                    observations++;
                    if (observations == revokeOnObservation) {
                        evidence = new ServiceLifecycle.DrainEvidence(false, true, true, true, true, true);
                    }
                    return evidence;
                }

                @Override
                public void close() {
                    closed++;
                }
            };
        }
    }
}
