/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.core.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxHelperConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixSocketBridgeConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.builtin.BashTool;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class ReadOnlyGitLocalReceiptTest {
    @TempDir
    Path root;

    private Path project;
    private Path scratch;
    private Path socket;

    @BeforeEach
    void setup() throws Exception {
        assumeTrue("Linux".equals(System.getProperty("os.name")));
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")));
        project = Files.createDirectory(root.resolve("project"));
        final var parent = Files.createDirectory(root.resolve("private"));
        scratch = Files.createDirectory(
                parent.resolve("scratch"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = Files.createDirectory(root.resolve("git-fixture")).resolve("bridge");
    }

    @ParameterizedTest
    @ValueSource(strings = {"interrupt", "cancel"})
    void interruptedOrCancelledQualifiedBashRetainsDebt(
            final String variant, @Fusion final CodingAgentConfiguration configured) throws Exception {
        final var cap = capability(TaskGitCapability.Authority.READ_ONLY_GIT_MEDIATION);
        final var config = new SandboxConfiguration(
                false,
                new SandboxHelperConfiguration(""),
                new SandboxFilesystemConfiguration(
                        List.of("${projectdir}", "${tempdir}"),
                        List.of("${projectdir}", "${tempdir}"),
                        List.of(),
                        List.of()),
                new SandboxNetworkConfiguration(List.of()),
                List.of(),
                configured.sandbox().macOs(),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
        final var evidence = new TaskToolEvidence();
        final var future = new AtomicReference<FutureTask<Void>>();
        final var interruptPreserved = new AtomicBoolean();
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                // The first synchronous stream event follows launch, before waiting for command completion.
                if ("cancel".equals(variant)) {
                    future.get().cancel(true);
                } else {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try (final var bridge = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var sandbox =
                        new SessionSandbox(config, new PermissionService(configured, project), policy(cap, false))) {
            bridge.bind(UnixDomainSocketAddress.of(socket));
            final var context = ToolContext.empty(project, sandbox).withTaskToolEvidence(evidence);
            final var task = new FutureTask<Void>(() -> {
                evidence.execute(new BashTool(emitter, null), Map.of("command", "printf local > interrupted"), context);
                interruptPreserved.set(Thread.currentThread().isInterrupted());
                return null;
            });
            future.set(task);
            final var thread = Thread.ofVirtual().start(task);
            thread.join();
            if ("cancel".equals(variant)) {
                assertTrue(task.isCancelled());
            } else {
                task.get();
            }
            assertTrue(interruptPreserved.get(), "sandbox cleanup must preserve the interrupt status");
            evidence.close();
            assertEquals(0, evidence.snapshot().active());
            assertEquals(1, evidence.snapshot().unresolvedEffects());
            assertFalse(evidence.snapshot().drained());
        }
    }

    private TaskGitCapability capability(final TaskGitCapability.Authority authority) {
        return new TaskGitCapability(
                "session",
                Map.of("fixture", "http://127.0.0.1:18443/git/fixture/repo.git"),
                "fixture",
                "a".repeat(40),
                socket,
                18443,
                authority);
    }

    private TaskSandboxPolicy policy(final TaskGitCapability capability, final boolean credentials) {
        return new TaskSandboxPolicy(
                "session",
                AgentMode.BUILD,
                project,
                project,
                scratch,
                Set.of("bash"),
                List.of(),
                List.of(),
                false,
                credentials
                        ? List.of(new SandboxCredentialGrant("fixture", "one", "a".repeat(64), "TOKEN"))
                        : List.of(),
                SandboxCredentialResolver.DENY,
                capability);
    }

    private static Stream<Arguments> localReceiptModes() {
        return Arrays.stream(TaskGitCapability.Authority.values())
                .flatMap(authority -> Stream.of(
                                "qualified",
                                "wrong-object",
                                "unqualified",
                                "extra-env",
                                "inherited-env",
                                "missing-bridge",
                                "wrong-bridge",
                                "extra-bridge",
                                "domains",
                                "credentials",
                                "ordinary",
                                "no-policy",
                                "nonzero",
                                "offline")
                        .map(variant -> Arguments.of(authority, variant)));
    }

    @ParameterizedTest
    @Execution(ExecutionMode.CONCURRENT)
    @MethodSource("localReceiptModes")
    @SuppressWarnings("try")
    void onlyExactBoundedAuthorityIssuesLocalReceipt(final TaskGitCapability.Authority authority, final String variant)
            throws Exception {
        final var cap = capability("unqualified".equals(variant) ? TaskGitCapability.Authority.UNQUALIFIED : authority);
        final var twin = capability(cap.authority());
        assertNotSame(cap, twin);
        final var env = new HashMap<>(cap.environment());
        if ("extra-env".equals(variant)) {
            env.put("EXTRA", "value");
        }
        final var offline = "offline".equals(variant);
        final var usesExtraBridge = "extra-bridge".equals(variant) || "wrong-bridge".equals(variant);
        final var snapshot = new SessionSandbox.Snapshot(
                List.of(project, scratch),
                List.of(project, scratch),
                List.of(),
                List.of(),
                "domains".equals(variant) ? List.of("example.invalid") : List.of());
        try (final var bridge = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var extra = usesExtraBridge ? ServerSocketChannel.open(StandardProtocolFamily.UNIX) : null) {
            bridge.bind(UnixDomainSocketAddress.of(socket));
            final var extraSocket = socket.resolveSibling("extra");
            if (extra != null) {
                extra.bind(UnixDomainSocketAddress.of(extraSocket));
            }
            final var backend = new LinuxSandbox(Files.createDirectory(root.resolve("control")), "");
            final List<SandboxUnixSocketBridgeConfiguration> bridges = offline || "missing-bridge".equals(variant)
                    ? List.of()
                    : "extra-bridge".equals(variant)
                            ? List.of(
                                    cap.bridge(),
                                    new SandboxUnixSocketBridgeConfiguration(extraSocket.toString(), 18444))
                            : "wrong-bridge".equals(variant)
                                    ? List.of(new SandboxUnixSocketBridgeConfiguration(extraSocket.toString(), 18444))
                                    : List.of(cap.bridge());
            final Callable<Sandbox.Command> launch = () -> backend.launch(
                    new ProcessBuilder(
                                    "/bin/bash", "-c", "nonzero".equals(variant) ? "exit 7" : "printf local > result")
                            .directory(project.toFile())
                            .redirectErrorStream(true),
                    snapshot,
                    scratch,
                    () -> {},
                    new SandboxEnvironmentConfiguration(
                            "inherited-env".equals(variant) ? List.of("PATH") : List.of(), offline ? Map.of() : env),
                    bridges,
                    !"ordinary".equals(variant),
                    "no-policy".equals(variant) ? null : policy(cap, "credentials".equals(variant)),
                    offline ? null : "wrong-object".equals(variant) ? twin : cap);
            if ("inherited-env".equals(variant)) {
                assertThrows(SecurityException.class, launch::call);
                return;
            }
            try (final var command = launch.call()) {
                assertFalse(LinuxSandbox.completedReadOnlyGitLocalEffects(command, cap));
                assertFalse(LinuxSandbox.completedMediatedGitLocalEffects(command, cap));
                assertTrue(command.process().waitFor(10, TimeUnit.SECONDS));
                final var output =
                        new String(command.process().getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(
                        "nonzero".equals(variant) ? 7 : 0, command.process().exitValue(), output);
                command.close();
                final var qualified =
                        "qualified".equals(variant) && authority != TaskGitCapability.Authority.UNQUALIFIED;
                assertEquals(qualified, LinuxSandbox.completedMediatedGitLocalEffects(command, cap));
                assertEquals(
                        qualified && authority == TaskGitCapability.Authority.READ_ONLY_GIT_MEDIATION,
                        LinuxSandbox.completedReadOnlyGitLocalEffects(command, cap));
                assertFalse(LinuxSandbox.completedMediatedGitLocalEffects(command, twin));
                assertFalse(LinuxSandbox.completedMediatedGitLocalEffects(command, null));
                final Sandbox.Command impostor = new Sandbox.Command() {
                    @Override
                    public Process process() {
                        return command.process();
                    }

                    @Override
                    public void close() {}
                };
                assertFalse(LinuxSandbox.completedMediatedGitLocalEffects(impostor, cap));
                assertFalse(LinuxSandbox.completedReadOnlyGitLocalEffects(impostor, cap));
                assertFalse(LinuxSandbox.completedReadOnlyGitLocalEffects(command, twin));
                assertFalse(LinuxSandbox.completedReadOnlyGitLocalEffects(command, null));
                assertEquals(offline, LinuxSandbox.completedOfflineEffects(command));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = TaskGitCapability.Authority.class,
            names = {"READ_ONLY_GIT_MEDIATION", "MEDIATED_GIT_PUBLICATION"})
    void sessionBashRetiresOnlyItsOwnSuccessfulLocalOperation(
            final TaskGitCapability.Authority authority, @Fusion final CodingAgentConfiguration configured)
            throws Exception {
        final var cap = capability(authority);
        final var config = new SandboxConfiguration(
                false,
                new SandboxHelperConfiguration(""),
                new SandboxFilesystemConfiguration(
                        List.of("${projectdir}", "${tempdir}"),
                        List.of("${projectdir}", "${tempdir}"),
                        List.of(),
                        List.of()),
                new SandboxNetworkConfiguration(List.of()),
                List.of(),
                configured.sandbox().macOs(),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
        final EventSender emitter = new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {}
        });
        final var evidence = new TaskToolEvidence();
        try (final var bridge = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                final var sandbox =
                        new SessionSandbox(config, new PermissionService(configured, project), policy(cap, false))) {
            bridge.bind(UnixDomainSocketAddress.of(socket));
            // Fixed read-only fixture, no repository/provider authority. Controller effects are tested separately.
            final var response = new FutureTask<Void>(() -> {
                // Linux validates the socket with an empty stream connection before the command connects.
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (final var peer = bridge.accept()) {
                        final var request = ByteBuffer.allocate(1);
                        if (peer.read(request) < 0) {
                            continue;
                        }
                        assertEquals('R', request.array()[0]);
                        final var bytes = ByteBuffer.wrap("fixture\n".getBytes(StandardCharsets.US_ASCII));
                        while (bytes.hasRemaining()) {
                            peer.write(bytes);
                        }
                        return null;
                    }
                }
                throw new AssertionError("No fixture read request");
            });
            final var server = Thread.ofVirtual().start(response);
            final var context = ToolContext.empty(project, sandbox).withTaskToolEvidence(evidence);
            final var bash = new BashTool(emitter, null);
            try {
                final var result = evidence.execute(
                        bash,
                        Map.of(
                                "command",
                                "set -eu; exec 3<>/dev/tcp/127.0.0.1/18443; printf R >&3; IFS= read -r reply <&3; "
                                        + "test \"$reply\" = fixture; printf local > result"),
                        context);
                assertTrue(result.success(), result.output());
                assertTrue(result.output().contains("Exit code: 0"), result.output());
                response.get(10, TimeUnit.SECONDS);
                assertEquals("local", Files.readString(project.resolve("result")));
                assertEquals(0, evidence.snapshot().unresolvedEffects());
                evidence.execute(bash, Map.of("command", "printf partial > partial; exit 7"), context);
                assertEquals(1, evidence.snapshot().unresolvedEffects());
                evidence.execute(bash, Map.of("command", "printf later > later"), context);
                assertEquals(1, evidence.snapshot().unresolvedEffects(), "success never clears earlier debt");
                evidence.close();
                assertFalse(evidence.snapshot().drained());
            } finally {
                server.interrupt();
                server.join();
            }
        }
    }
}
