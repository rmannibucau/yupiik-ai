/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.service.ServiceCommandRunner;
import io.yupiik.ia.agent.bestie.service.ServiceControllerProcess;
import io.yupiik.ia.agent.bestie.service.ServiceInstaller;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uses discovered generated production producers; only the process transport is replaced. */
class BestieServiceLifecycleProducerTest {
    @TempDir
    Path root;

    @Test
    void discoveredReadinessUsesSeparateControllerChallengeWithoutConstructingAnyLlmBean() throws Exception {
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin/java").toString(),
                        "-XX:TieredStopAtLevel=1",
                        "-cp",
                        System.getProperty("java.class.path"),
                        ServiceControllerProcess.class.getName(),
                        root.resolve("bestie").toString(),
                        "empty")
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try (final var output = new BufferedReader(new InputStreamReader(process.getInputStream()));
                final var container = container(new ArrayList<>(), false, true);
                final var probe = container.lookup(ServiceLifecycle.HealthProbe.class)) {
            assertEquals(
                    "ready",
                    CompletableFuture.supplyAsync(() -> {
                                try {
                                    return output.readLine();
                                } catch (final IOException failure) {
                                    throw new UncheckedIOException(failure);
                                }
                            })
                            .get(15, TimeUnit.SECONDS));
            final var observed = probe.instance().observe();
            assertTrue(observed.ready(), observed.detail());
            assertFalse(observed.degraded());
            try (final var drain = container.lookup(ServiceLifecycle.DrainController.class);
                    final var lease = drain.instance().stopAdmissionsAndDrain(root.resolve("bestie"))) {
                assertTrue(lease.currentEvidence().ownershipResolved());
                assertFalse(probe.instance().observe().ready());
            }
            process.getOutputStream().write('\n');
            process.getOutputStream().flush();
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertFalse(probe.instance().observe().ready());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void productionDiscoveryInspectPreviewAndGenerationAreInert() throws Exception {
        final var commands = new ArrayList<List<String>>();
        try (final var container = container(commands, false, false);
                final var lifecycle = container.lookup(ServiceLifecycle.class);
                final var renderer = container.lookup(ServiceInstaller.class);
                final var owners = container.lookup(BestieActivityOwners.class)) {
            assertNull(((Map<?, ?>) owners.instance().snapshot().get("service")).get("installed"));
            final var api = lifecycle.instance();
            assertFalse(api.inspect().installed());
            assertEquals("unknown", api.inspect().active());
            assertFalse(api.status().installed());
            final var service = (Map<?, ?>) owners.instance().snapshot().get("service");
            assertEquals(false, service.get("installed"));
            assertNull(service.get("ready"));
            assertEquals("last-recorded", service.get("quality"));
            final var revision = owners.instance().snapshot().get("revision");
            assertEquals(revision, owners.instance().snapshot().get("revision"));
            assertFalse(Files.exists(root.resolve("bestie")));
            assertFalse(Files.exists(root.resolve("units")));
            final var request = request();
            assertEquals(renderer.instance().generate(request), api.preview(request));
            assertTrue(commands.isEmpty());
            assertFalse(Files.exists(root.resolve("units")));
            assertNoRuntimeState();
        }
    }

    @Test
    void explicitInstallAndStatusUseRealRunnerButMissingDrainBlocksStopAndRemove() throws Exception {
        final var commands = new ArrayList<List<String>>();
        try (final var container = container(commands, false, false);
                final var lifecycle = container.lookup(ServiceLifecycle.class);
                final var owners = container.lookup(BestieActivityOwners.class)) {
            final var api = lifecycle.instance();
            api.install(request(), false);
            assertEquals(
                    List.of("/usr/bin/systemd-analyze", "/usr/bin/systemctl"),
                    commands.stream().map(List::getFirst).toList());
            assertEquals(List.of("/usr/bin/systemctl", "--user", "daemon-reload"), commands.getLast());
            assertTrue(api.inspect().installed());
            final var status = api.status();
            assertEquals("disabled", status.enabled());
            assertEquals("inactive", status.active());
            assertFalse(status.coordinator().ready());
            assertTrue(status.coordinator().detail().startsWith("unknown"));
            final var countBeforeRead = commands.size();
            final var service = (Map<?, ?>) owners.instance().snapshot().get("service");
            assertEquals(true, service.get("installed"));
            assertEquals("disabled", service.get("enabled"));
            assertEquals("inactive", service.get("active"));
            assertNull(service.get("ready"));
            owners.instance().snapshot();
            assertEquals(countBeforeRead, commands.size(), "Activity reads never query the manager or health");
            final var unit = Files.readString(root.resolve("units/bestie.service"));
            final var count = commands.size();
            for (final var remove : List.of(false, true)) {
                final var failure = assertThrows(IOException.class, () -> {
                    if (remove) {
                        api.remove();
                    } else {
                        api.stop();
                    }
                });
                assertNotNull(failure.getMessage());
                assertEquals(count, commands.size());
                assertEquals(unit, Files.readString(root.resolve("units/bestie.service")));
                assertTrue(api.inspect().installed());
            }
            assertFalse(commands.stream()
                    .anyMatch(argv -> argv.contains("start") || argv.contains("enable") || argv.contains("stop")));
            assertNoRuntimeState();
        }
    }

    @Test
    void managerActiveIsNotAuthenticatedReadinessOrDrainEvidence() throws Exception {
        final var commands = new ArrayList<List<String>>();
        try (final var container = container(commands, false, true);
                final var lifecycle = container.lookup(ServiceLifecycle.class)) {
            final var api = lifecycle.instance();
            api.install(request(), false);
            final var status = api.status();
            assertEquals("active", status.active());
            assertFalse(status.coordinator().ready());
            assertTrue(status.coordinator().degraded());
            assertTrue(status.coordinator().detail().startsWith("unknown"));
            final var count = commands.size();
            assertThrows(IOException.class, api::stop);
            assertThrows(IOException.class, api::remove);
            assertEquals(count, commands.size());
            assertTrue(api.inspect().installed());
            assertNoRuntimeState();
        }
    }

    @Test
    void explicitInstallFailureNeverInstallsOrActivates() throws Exception {
        final var commands = new ArrayList<List<String>>();
        try (final var container = container(commands, true, false);
                final var lifecycle = container.lookup(ServiceLifecycle.class)) {
            final var api = lifecycle.instance();
            final var failure = assertThrows(IOException.class, () -> api.install(request(), false));
            assertFalse(failure.getMessage().contains("secret output"));
            assertEquals(1, commands.size());
            assertEquals("/usr/bin/systemd-analyze", commands.getFirst().getFirst());
            assertFalse(api.inspect().installed());
            assertNoRuntimeState();
        }
    }

    private void assertNoRuntimeState() {
        for (final var path : List.of("bestie/sessions", "bestie/control", "bestie/state", "bestie/tasks")) {
            assertFalse(Files.exists(root.resolve(path)), path);
        }
    }

    private ServiceInstaller.Request request() throws IOException {
        final var home = Files.createDirectory(root.resolve("bestie"));
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(root.resolve("configuration.json"), "{}");
        final var executable = Files.writeString(root.resolve("never-executed"), "fixture, not executable content");
        assertTrue(executable.toFile().setExecutable(true, true));
        return new ServiceInstaller.Request(home, base, executable, null, null, null, null);
    }

    private RuntimeContainer container(
            final List<List<String>> commands, final boolean failVerify, final boolean managerActive) {
        final var args = List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        final var values = Map.of(
                "user.home", root.toString(),
                "yca.bestie.service.unitDirectory", root.resolve("units").toString(),
                "yca.bestie.service.runtimeDirectory", root.resolve("runtime").toString(),
                "yca.bestie.service.busAddress", "unix:path=" + root.resolve("runtime/bus"));
        final ServiceCommandRunner.Transport transport = (argv, environment) -> {
            commands.add(List.copyOf(argv));
            assertEquals(root.toString(), environment.get("HOME"));
            assertEquals(root.resolve("runtime").toString(), environment.get("XDG_RUNTIME_DIR"));
            assertEquals("unix:path=" + root.resolve("runtime/bus"), environment.get("DBUS_SESSION_BUS_ADDRESS"));
            assertEquals(
                    Set.of(
                            "HOME",
                            "XDG_RUNTIME_DIR",
                            "DBUS_SESSION_BUS_ADDRESS",
                            "LANG",
                            "SYSTEMD_PAGER",
                            "SYSTEMD_COLORS"),
                    environment.keySet());
            return new CompletedProcess(
                    failVerify
                            ? 1
                            : argv.contains("is-enabled") ? 1 : argv.contains("is-active") && !managerActive ? 3 : 0,
                    failVerify
                            ? "secret output"
                            : argv.contains("is-enabled")
                                    ? "disabled\n"
                                    : argv.contains("is-active") ? managerActive ? "active\n" : "inactive\n" : "");
        };
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, ConfigurationSource.class, () -> values::get))
                .register(new FusionModule() {
                    @Override
                    public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                        return (container, bean) -> {
                            if (bean.type() == ServiceCommandRunner.Transport.class) {
                                return new ProvidedInstanceBean<>(
                                        DefaultScoped.class, ServiceCommandRunner.Transport.class, () -> transport);
                            }
                            if (bean.type() == Clock.class) {
                                return new ProvidedInstanceBean<>(
                                        DefaultScoped.class,
                                        Clock.class,
                                        () -> Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC));
                            }
                            if (bean.type() == ProviderManager.class) {
                                return forbidden(ProviderManager.class);
                            }
                            if (bean.type() == ChatClient.class) {
                                return forbidden(ChatClient.class);
                            }
                            if (bean.type() == WorkerRuntime.class) {
                                return forbidden(WorkerRuntime.class);
                            }
                            if (bean.type() == BestieCoordinator.class) {
                                return forbidden(BestieCoordinator.class);
                            }
                            return bean;
                        };
                    }
                })
                .start();
    }

    private <T> FusionBean<T> forbidden(final Class<T> type) {
        return new ProvidedInstanceBean<>(DefaultScoped.class, type, () -> {
            throw new AssertionError("Service composition must not construct " + type.getSimpleName());
        });
    }

    private static final class CompletedProcess extends Process {
        private final int exit;
        private final InputStream output;

        private CompletedProcess(final int exit, final String output) {
            this.exit = exit;
            this.output = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return output;
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            return exit;
        }

        @Override
        public int exitValue() {
            return exit;
        }

        @Override
        public boolean isAlive() {
            return false;
        }

        @Override
        public void destroy() {
            fail("Completed process must not be destroyed");
        }
    }
}
