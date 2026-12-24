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
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.observability.BestieObservation;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real generated coordinator and owner listener, authenticated local control; no model or HTTP. */
public class BestieOwnerHooksTest {
    @TempDir
    private Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void admittedPinAndAuthenticatedHeartbeatArePassiveIndependentFacts(final boolean hasPin) throws Exception {
        final var root = Files.createTempDirectory(Path.of("/tmp/yca-work"), "oh-");
        final var home = root.resolve("bestie");
        final var barrierPath = root.resolve("barrier.sock");
        try (final var support = new ArtifactTestSupport(root);
                final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var barrier = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            final var now = Instant.parse("2026-11-29T12:00:00Z");
            support.clock().set(now.toEpochMilli());
            barrier.bind(UnixDomainSocketAddress.of(barrierPath));
            final var accepted = executor.submit(barrier::accept);
            final var task = support.mapper().fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"auditor","project":"project","prompt":"private-task-prose",
                 "executionPolicy":"audit","mode":"BUILD","modelRef":"$p/m",
                 "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":4,
                           "maxRequests":2,"maxInputTokens":1000,"maxOutputTokens":200,"maxToolCalls":2,
                           "maxResultBytes":65536,"maxArtifactBytes":65536}}
                """);
            final var catalog = new CoordinatorModels.Catalog(
                    "config-v1", Map.of("audit", new CoordinatorModels.Task("task-v1", task)), Map.of());
            final var pin = new WorkerSessionPin(
                    "p",
                    "m",
                    "private-endpoint",
                    "digest",
                    "digest",
                    "private-system-prose",
                    "private-agent-prose",
                    "/private-task",
                    "/private-workspace",
                    null,
                    List.of(),
                    List.of(),
                    List.of("read"),
                    16000,
                    1024,
                    false,
                    List.of());
            final var authority = new AdmissionAuthority() {
                @Override
                public Pin authorize(
                        final CoordinatorModels.Catalog current,
                        final String id,
                        final TaskDefinition definition,
                        final Map<String, TaskDefinition.Value> inputs) {
                    return new Pin(
                            new TaskValidationService.Bindings(
                                    Set.of("auditor"),
                                    Set.of("project"),
                                    Set.of("audit"),
                                    Set.of("$p/m"),
                                    Set.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    "admission"),
                            hasPin
                                    ? Map.of(
                                            WorkerSessionPin.KEY,
                                            support.mapper().toString(pin))
                                    : Map.of(),
                            List.of());
                }

                @Override
                public void revalidate(final CoordinatorModels.RunSpec spec) {}
            };
            final var args = List.of(
                    "bestie",
                    "management",
                    "--storageHome",
                    root.toString(),
                    "--bestie-execution-tempRoot",
                    temporary.resolve("scratch").toString());
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                            .register(new FusionModule() {
                                @Override
                                public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                    return (runtime, bean) -> {
                                        if (bean.type() == Clock.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, Clock.class, support::clock);
                                        }
                                        if (bean.type() == ConfigurationCatalog.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class,
                                                    ConfigurationCatalog.class,
                                                    () -> new ConfigurationCatalog(null, null) {
                                                        @Override
                                                        public CoordinatorModels.Catalog get() {
                                                            return catalog;
                                                        }
                                                    });
                                        }
                                        if (bean.type() == AdmissionAuthority.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, AdmissionAuthority.class, () -> authority);
                                        }
                                        if (bean.type() == WorkerLauncher.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, WorkerLauncher.class, () -> {
                                                        try (final var emitter = runtime.lookup(EventSender.class)) {
                                                            return WorkerLauncher.create(
                                                                    home.resolve("control"),
                                                                    support.mapper(),
                                                                    List.of(
                                                                            Path.of(
                                                                                            System.getProperty(
                                                                                                    "java.home"),
                                                                                            "bin/java")
                                                                                    .toString(),
                                                                            "-XX:TieredStopAtLevel=1",
                                                                            "-cp",
                                                                            System.getProperty("java.class.path"),
                                                                            BestieOwnerHooksTest.class.getName(),
                                                                            root.toString(),
                                                                            barrierPath.toString()),
                                                                    emitter.instance());
                                                        }
                                                    });
                                        }
                                        if (bean.type() == ChatClient.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ChatClient.class, () -> {
                                                        throw new AssertionError(
                                                                "Observation must not resolve ChatClient");
                                                    });
                                        }
                                        if (bean.type() == ProviderManager.class) {
                                            return new ProvidedInstanceBean<>(
                                                    DefaultScoped.class, ProviderManager.class, () -> {
                                                        throw new AssertionError(
                                                                "Observation must not resolve ProviderManager");
                                                    });
                                        }
                                        return bean;
                                    };
                                }
                            })
                            .start();
                    final var owner = container.lookup(BestieActivityOwners.class);
                    final var coordinator = container.lookup(BestieCoordinator.class);
                    final var emitter = container.lookup(EventSender.class)) {
                // beanMapper sees definitions, not construction; actual model lookup is forbidden below by fixture
                // scope.
                assertTrue(((List<?>) owner.instance().snapshot().get("records")).isEmpty());
                final var admitted = coordinator.instance().runNow("owner", "run", "audit", "task-v1", Map.of());
                assertNull(worker(owner.instance()).get("heartbeatAt"));
                assertEquals("unknown", worker(owner.instance()).get("heartbeatStatus"));
                coordinator.instance().tick();
                try (final var peer = accepted.get(10, TimeUnit.SECONDS);
                        final var input = new DataInputStream(Channels.newInputStream(peer));
                        final var output = new DataOutputStream(Channels.newOutputStream(peer))) {
                    assertEquals(
                            "unauthenticated-rejected",
                            executor.submit(() -> input.readUTF()).get(10, TimeUnit.SECONDS));
                    assertNull(worker(owner.instance()).get("heartbeatAt"));
                    assertEquals("unknown", worker(owner.instance()).get("heartbeatStatus"));
                    output.writeUTF("register");
                    output.flush();
                    assertEquals(
                            "registered", executor.submit(() -> input.readUTF()).get(10, TimeUnit.SECONDS));
                    final var registered = worker(owner.instance());
                    assertEquals(now.toString(), registered.get("heartbeatAt"));
                    assertEquals(hasPin ? "p" : null, registered.get("provider"));
                    assertEquals(hasPin ? "m" : null, registered.get("model"));
                    assertEquals(hasPin ? 16000 : null, registered.get("contextTokenLimit"));
                    assertEquals(hasPin ? 1024 : null, registered.get("outputTokenLimit"));
                    assertEquals(4, registered.get("maxTurns"));
                    assertFalse(registered.toString().contains("private-"));
                    support.clock().set(now.plusSeconds(5).toEpochMilli());
                    output.writeUTF("heartbeat");
                    output.flush();
                    assertEquals(
                            "heartbeat", executor.submit(() -> input.readUTF()).get(10, TimeUnit.SECONDS));
                    final var heartbeat = worker(owner.instance());
                    assertEquals(now.plusSeconds(5).toString(), heartbeat.get("heartbeatAt"));
                    assertEquals(registered.get("routeObservedAt"), heartbeat.get("routeObservedAt"));
                    support.clock().set(now.plusSeconds(36).toEpochMilli());
                    final var current = coordinator.instance().task(admitted.id());
                    emitter.instance()
                            .emit(new BestieObservation.RunChanged(
                                    BestieEvents.id(admitted.id()),
                                    "task",
                                    (String) heartbeat.get("workerId"),
                                    current.generation(),
                                    current.invocation(),
                                    RunStatus.RUNNING,
                                    RunStatus.FINISHING,
                                    false));
                    final var staged = worker(owner.instance());
                    assertEquals("last-recorded", staged.get("quality"));
                    assertEquals("stale", staged.get("heartbeatStatus"));
                    assertEquals(heartbeat.get("heartbeatAt"), staged.get("heartbeatAt"));
                    assertEquals(registered.get("routeObservedAt"), staged.get("routeObservedAt"));
                    final var revision = owner.instance().snapshot().get("revision");
                    owner.instance().snapshot();
                    assertEquals(revision, owner.instance().snapshot().get("revision"));
                    output.writeUTF("exit");
                    output.flush();
                    assertEquals("done", executor.submit(() -> input.readUTF()).get(10, TimeUnit.SECONDS));
                }
            }
        } finally {
            try (final var paths = Files.walk(root)) {
                for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static Map<?, ?> worker(final BestieActivityOwners owner) {
        return ((List<?>) owner.snapshot().get("records"))
                .stream()
                        .map(Map.class::cast)
                        .filter(row -> "worker".equals(row.get("kind")))
                        .findFirst()
                        .orElseThrow();
    }

    /** Synthetic child speaks the actual authenticated protocol, with no provider or worker runtime. */
    public static void main(final String[] args) throws Exception {
        try (final var mapper = FixtureJsonMappers.forRecords(
                        WorkerProtocol.Launch.class, WorkerProtocol.Request.class, WorkerProtocol.Reply.class);
                final var launchInput = new DataInputStream(System.in);
                final var barrier = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            final var launch = WorkerProtocol.read(mapper, WorkerProtocol.Launch.class, launchInput);
            barrier.connect(UnixDomainSocketAddress.of(args[1]));
            try (final var signal = new DataOutputStream(Channels.newOutputStream(barrier));
                    final var command = new DataInputStream(Channels.newInputStream(barrier))) {
                try (final var forged = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    forged.connect(UnixDomainSocketAddress.of(launch.socket()));
                    WorkerProtocol.write(
                            mapper,
                            packet(launch, "wrong", WorkerProtocol.Operation.HEARTBEAT, 1, launch.revision()),
                            new DataOutputStream(Channels.newOutputStream(forged)));
                    assertThrows(
                            EOFException.class,
                            () -> WorkerProtocol.read(
                                    mapper,
                                    WorkerProtocol.Reply.class,
                                    new DataInputStream(Channels.newInputStream(forged))));
                }
                signal.writeUTF("unauthenticated-rejected");
                signal.flush();
                assertEquals("register", command.readUTF());
                try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    channel.connect(UnixDomainSocketAddress.of(launch.socket()));
                    final var input = new DataInputStream(Channels.newInputStream(channel));
                    final var output = new DataOutputStream(Channels.newOutputStream(channel));
                    WorkerProtocol.write(
                            mapper,
                            packet(
                                    launch,
                                    launch.credential(),
                                    WorkerProtocol.Operation.REGISTER,
                                    1,
                                    launch.revision()),
                            output);
                    final var registration = WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input);
                    assertTrue(registration.allowed());
                    signal.writeUTF("registered");
                    signal.flush();
                    assertEquals("heartbeat", command.readUTF());
                    WorkerProtocol.write(
                            mapper,
                            packet(
                                    launch,
                                    launch.credential(),
                                    WorkerProtocol.Operation.HEARTBEAT,
                                    2,
                                    registration.revision()),
                            output);
                    assertTrue(WorkerProtocol.read(mapper, WorkerProtocol.Reply.class, input)
                            .allowed());
                    signal.writeUTF("heartbeat");
                    signal.flush();
                    assertEquals("exit", command.readUTF());
                    signal.writeUTF("done");
                    signal.flush();
                }
            }
        }
    }

    private static WorkerProtocol.Request packet(
            final WorkerProtocol.Launch launch,
            final String credential,
            final WorkerProtocol.Operation operation,
            final long sequence,
            final long revision) {
        final var process = ProcessHandle.current();
        return new WorkerProtocol.Request(
                1,
                credential,
                launch.boot(),
                launch.runId(),
                launch.attempt(),
                launch.generation(),
                revision,
                sequence,
                "request-" + sequence,
                operation,
                process.pid(),
                process.info().startInstant().orElseThrow().toString(),
                null,
                0,
                0,
                null,
                null);
    }
}
