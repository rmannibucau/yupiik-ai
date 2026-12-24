/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.configuration.SecretRedactionMode;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.todo.TodoItem;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SessionRuntimeFactory} isolation: every session gets its own
 * permissions, feedback gate, usage tracker, todo list and chat settings, and
 * nothing leaks from one tab into another (the original motivation for the
 * tab work: unrelated processes shared nothing; tabs must share the process
 * budget but nothing conversation-scoped).
 */
@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = SessionRuntimeTest.SessionConfigurationModule.class)
class SessionRuntimeTest {

    @TempDir
    static Path storageHome;

    @Fusion
    CodingAgentConfiguration configuration;

    private JsonMapper mapper;

    @BeforeEach
    void bindMapper(final JsonMapper mapper) throws IOException {
        this.mapper = mapper;
        // The class-owned configuration has a stable path; every test still starts with empty storage.
        try (final var paths = Files.walk(storageHome)) {
            for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (!path.equals(storageHome)) {
                    Files.delete(path);
                }
            }
        }
    }

    private SessionRuntimeFactory factory() {
        return factory(null);
    }

    private SessionRuntimeFactory factory(final SecretRedactor redactor) {
        return new SessionRuntimeFactory(
                new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                new SubagentDeliveryBus(),
                new ChatClient() {},
                null,
                new ToolExecutionService(configuration, null, List.of()),
                configuration,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                mapper,
                null,
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null, // memory production policy
                null, // quota store
                redactor,
                null);
    }

    @Test
    void closingRuntimeClearsOnlyItsSecretProvenanceAndMode() {
        final var vault = new SecretVault();
        final var modes = new SecretSessionModes();
        final var redactor = new SecretRedactor(new SecretRegistry(configuration, List.of(), vault, List.of()), modes);
        final var factory = factory(redactor);
        final var first = factory.create("tab", "s1", storageHome);
        final var second = factory.create("tab", "s2", storageHome);
        try {
            vault.record("s1", "fake-first", "real-first");
            vault.record("s2", "fake-second", "real-second");
            modes.set("s1", SecretRedactionMode.PASSTHROUGH);
            modes.set("s2", SecretRedactionMode.PASSTHROUGH);
            first.close();
            first.close();
            assertEquals(0, vault.count("s1"));
            assertNull(modes.of("s1"));
            assertEquals("real-second", vault.realOf("s2", "fake-second"));
            assertEquals(SecretRedactionMode.PASSTHROUGH, modes.of("s2"));
        } finally {
            first.close();
            second.close();
        }
        assertEquals(0, vault.count("s2"));
        assertNull(modes.of("s2"));
    }

    @Test
    void loopCloseFailureStillReleasesOwnedScratchAndSecrets() {
        final var vault = new SecretVault();
        final var modes = new SecretSessionModes();
        final var redactor = new SecretRedactor(new SecretRegistry(configuration, List.of(), vault, List.of()), modes);
        final var permissions = new PermissionService(configuration, storageHome);
        final var sandbox = SessionSandbox.forSession(
                configuration.sandbox(), configuration.resolveWorkingDir(), storageHome, permissions, "s1");
        final var failure = new IllegalStateException("close failure");
        final var loop = new AgentLoop(storageHome, sandbox) {
            @Override
            public void close() {
                throw failure;
            }
        };
        final var runtime = new SessionRuntime(
                loop, permissions, null, null, null, null, null, null, null, "s1", storageHome, sandbox, redactor);
        vault.record("s1", "fake", "real");
        modes.set("s1", SecretRedactionMode.PASSTHROUGH);
        assertSame(failure, assertThrows(IllegalStateException.class, runtime::close));
        assertFalse(Files.exists(sandbox.tempDir()));
        assertEquals(0, vault.count("s1"));
        assertNull(modes.of("s1"));
        runtime.close();
    }

    @Test
    void taskFactoryBindsMandatoryAuthorityAndRevokesBeforeLoopClose() throws Exception {
        final var workspace = Files.createDirectory(storageHome.resolve("task-workspace"));
        final var directory = Files.createDirectory(storageHome.resolve("task-directory"));
        final var scratch = Files.createDirectories(
                storageHome.resolve("attempts/scope"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var policy = new TaskSandboxPolicy(
                "attempt", AgentMode.BUILD, directory, workspace, scratch, Set.of("read"), List.of(), List.of(), false);
        final var runtime = factory()
                .createTask("task", "task", List.of(new ReadFileTool(configuration)), configuration.sandbox(), policy);
        final var revoked = new AtomicBoolean();
        runtime.sandbox().own(() -> revoked.set(true));
        assertEquals(workspace, runtime.workdir());
        assertSame(policy, runtime.sandbox().taskPolicy());
        assertEquals(AgentMode.BUILD, runtime.permissions().mode());
        assertThrows(SecurityException.class, () -> runtime.permissions().setPermissionMode(PermissionMode.FULL_YOLO));
        assertThrows(SecurityException.class, () -> runtime.permissions().setMode(AgentMode.PLAN));
        runtime.close();
        assertTrue(revoked.get());
        assertThrows(SecurityException.class, () -> runtime.sandbox().requireRead(workspace));
        assertTrue(Files.isDirectory(workspace));
    }

    @Test
    void actualModeSwitchRevokesSandboxGrantsIndependentlyOfToolPermissions() throws Exception {
        for (final var permissionMode : List.of(PermissionMode.ASK, PermissionMode.AUTO_EDIT, PermissionMode.YOLO)) {
            final var permissions = new PermissionService(configuration, storageHome);
            permissions.setPermissionMode(permissionMode);
            permissions.grantSession("unrelated-tool");
            final var decision = new AtomicReference<>(ApprovalGate.Result.ALLOW_SESSION);
            permissions.setGate(request -> decision.get());
            try (final var sandbox = sandbox(permissions)) {
                final var runtime =
                        new SessionRuntime(null, permissions, null, null, null, null, null, null, storageHome, sandbox);
                final var outside = storageHome.resolve("outside");
                final var destination = URI.create("https://8.8.8.8");
                for (final var next : List.of(AgentMode.BUILD, AgentMode.PLAN)) {
                    decision.set(ApprovalGate.Result.ALLOW_SESSION);
                    sandbox.request("filesystem", outside.toString(), true);
                    sandbox.requireNetwork(destination);
                    decision.set(ApprovalGate.Result.DENY);

                    // Reasserting the effective modes preserves capabilities.
                    runtime.permissions().setMode(permissions.mode());
                    permissions.setPermissionMode(permissionMode);
                    sandbox.requireRead(outside);
                    sandbox.requireWrite(outside);
                    sandbox.requireNetwork(destination);

                    permissions.setPermissionMode(permissionMode);
                    runtime.permissions().setMode(next);
                    assertThrows(SecurityException.class, () -> sandbox.requireRead(outside));
                    assertThrows(SecurityException.class, () -> sandbox.requireWrite(outside));
                    assertThrows(SecurityException.class, () -> sandbox.requireNetwork(destination));
                    // Only dynamic sandbox capabilities were removed; configured policy survives.
                    sandbox.requireRead(storageHome.resolve("project"));
                    sandbox.requireNetwork(URI.create("https://1.1.1.1"));
                    assertTrue(permissions.sessionGrants().isEmpty());
                }
            }
        }
    }

    @Test
    void permissionModeSwitchRevokesGrantsAndReenablesConfiguredSandbox() throws Exception {
        final var permissions = new PermissionService(configuration, storageHome);
        final var decision = new AtomicReference<>(ApprovalGate.Result.ALLOW_SESSION);
        permissions.setGate(request -> decision.get());
        try (final var sandbox = sandbox(permissions)) {
            final var runtime =
                    new SessionRuntime(null, permissions, null, null, null, null, null, null, storageHome, sandbox);
            final var outside = storageHome.resolve("outside");
            sandbox.request("filesystem", outside.toString(), true);
            sandbox.request("network", "8.8.8.8:443", false);
            permissions.grantSession("write");
            runtime.permissions().setPermissionMode(PermissionMode.FULL_YOLO);
            assertFalse(sandbox.enabled());
            sandbox.requireWrite(outside);
            sandbox.requireNetwork(URI.create("https://127.0.0.1"));
            decision.set(ApprovalGate.Result.DENY);
            runtime.permissions().setPermissionMode(PermissionMode.YOLO);
            assertTrue(sandbox.enabled());
            assertTrue(permissions.sessionGrants().isEmpty());
            assertThrows(SecurityException.class, () -> sandbox.requireRead(outside));
            assertThrows(SecurityException.class, () -> sandbox.requireNetwork(URI.create("https://8.8.8.8")));
            sandbox.requireRead(storageHome.resolve("project"));
            sandbox.requireNetwork(URI.create("https://1.1.1.1"));
        }
    }

    @Test
    void permissionModeSwitchExpiresPendingSandboxApprovals() throws Exception {
        pendingSandboxApprovalsExpire(true);
    }

    @Test
    void modeSwitchExpiresPendingSandboxApprovals() throws Exception {
        pendingSandboxApprovalsExpire(false);
    }

    private void pendingSandboxApprovalsExpire(final boolean permissionModeChange) throws Exception {
        for (final var result : List.of(ApprovalGate.Result.ALLOW_ONCE, ApprovalGate.Result.ALLOW_SESSION)) {
            for (final var operation : List.of("read", "filesystem", "network", "automatic-network", "launch")) {
                final var permissions = new PermissionService(configuration, storageHome);
                final var entered = new CountDownLatch(1);
                final var release = new CountDownLatch(1);
                permissions.setGate(request -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(error);
                    }
                    return result;
                });
                try (final var sandbox = sandbox(permissions);
                        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    final var runtime = new SessionRuntime(
                            null, permissions, null, null, null, null, null, null, storageHome, sandbox);
                    final var target = storageHome.resolve("outside");
                    final var pending = executor.submit(() -> assertThrows(SecurityException.class, () -> {
                        switch (operation) {
                            case "read" -> sandbox.requireRead(target);
                            case "filesystem" -> sandbox.request(operation, target.toString(), true);
                            case "network" -> sandbox.request(operation, "8.8.8.8:443", false);
                            case "automatic-network" -> sandbox.requireNetwork(URI.create("https://8.8.8.8"));
                            default -> sandbox.launch(new ProcessBuilder("never-execute").directory(target.toFile()));
                        }
                    }));
                    entered.await();
                    try {
                        if (permissionModeChange) {
                            runtime.permissions().setPermissionMode(PermissionMode.FULL_YOLO);
                            runtime.permissions().setPermissionMode(PermissionMode.ASK);
                        } else {
                            runtime.permissions().setMode(AgentMode.BUILD);
                        }
                    } finally {
                        release.countDown();
                    }
                    pending.get();
                    permissions.setGate(request -> ApprovalGate.Result.DENY);
                    assertThrows(SecurityException.class, () -> sandbox.requireRead(target));
                    assertThrows(SecurityException.class, () -> sandbox.requireWrite(target));
                    assertThrows(SecurityException.class, () -> sandbox.requireNetwork(URI.create("https://8.8.8.8")));
                }
            }
        }
    }

    private SessionSandbox sandbox(final PermissionService permissions) throws Exception {
        final var project = Files.createDirectories(storageHome.resolve("project"));
        return new SessionSandbox(
                configuration.sandbox(), project, project, permissions, storageHome.resolve("scratch"));
    }

    @Test
    void launchSandboxOverrideIsSessionLocalAndRetainsPolicy() {
        final var factory = factory();
        final var inherited = factory.create("inherited", "inherited", storageHome);
        try {
            final var disabled = factory.create("disabled", "disabled", storageHome, false);
            try {
                final var enabled = factory.create("enabled", "enabled", null, storageHome, true);
                try {
                    assertTrue(inherited.sandbox().enabled());
                    assertFalse(disabled.sandbox().enabled());
                    assertTrue(enabled.sandbox().enabled());
                    assertTrue(configuration.sandbox().enabled(), "launch overrides must not mutate global policy");
                    final var blocked = URI.create("https://8.8.8.8");
                    disabled.sandbox().requireNetwork(blocked);
                    assertThrows(
                            SecurityException.class, () -> enabled.sandbox().requireNetwork(blocked));
                    enabled.sandbox().requireNetwork(URI.create("https://1.1.1.1"));
                    disabled.permissions().setPermissionMode(PermissionMode.FULL_YOLO);
                    disabled.permissions().setPermissionMode(PermissionMode.ASK);
                    assertFalse(disabled.sandbox().enabled(), "mode changes must retain the launch-time override");
                } finally {
                    enabled.close();
                }
            } finally {
                disabled.close();
            }
        } finally {
            inherited.close();
        }
    }

    @Test
    void routeApprovalsAreSessionOwnedAndClearedOnDisposal() {
        final var factory = factory();
        final var first = factory.create("k1", "s1", storageHome);
        final var second = factory.create("k2", "s2", storageHome);
        final var routes = first.permissions().subagentRoutes();
        assertTrue(routes.approve(
                "$private/main", "$external/model", request -> ApprovalGate.Result.ALLOW_SESSION, () -> false));
        assertTrue(routes.allows("$external/model"));
        assertFalse(second.permissions().subagentRoutes().allows("$external/model"));
        first.close();
        assertFalse(routes.allows("$external/model"));
        assertTrue(routes.routes().isEmpty());
        assertFalse(factory.create("k1", "s1", storageHome)
                .permissions()
                .subagentRoutes()
                .allows("$external/model"));
        second.close();
    }

    @Test
    void permissionsAndTodosAreIsolatedPerSession() {
        final var factory = factory();
        final var first = factory.create("k1", "s1", storageHome);
        final var second = factory.create("k2", "s2", storageHome);

        assertNotSame(first.permissions(), second.permissions());
        first.permissions().setMode(AgentMode.BUILD);
        assertEquals(AgentMode.BUILD, first.permissions().mode());
        assertNotSame(second.permissions().mode(), AgentMode.BUILD, "mode of one tab must not leak to the other");

        first.todos().replace(List.of(new TodoItem("only in tab one", "pending")));
        assertEquals(1, first.todos().all().size());
        assertTrue(second.todos().all().isEmpty(), "todos of one tab must not leak to the other");

        assertNotSame(first.usage(), second.usage());
        assertNotSame(first.feedback(), second.feedback());
        assertNotSame(first.loop(), second.loop());
    }

    @Test
    void todosArePersistedPerSessionIdentityNotFrontendKey() throws Exception {
        final var factory = factory();
        final var first = factory.create("same-tab", "s1", storageHome);
        final var second = factory.create("same-tab", "s2", storageHome);
        try {
            first.todos().replace(List.of(new TodoItem("first-session", "pending")));
            second.todos().replace(List.of(new TodoItem("second-session", "completed")));
        } finally {
            first.close();
            second.close();
        }
        final var resumedFirst = factory.create("different-tab", "s1", storageHome);
        final var resumedSecond = factory.create("different-tab", "s2", storageHome);
        try {
            assertEquals(
                    List.of(new TodoItem("first-session", "pending")),
                    resumedFirst.todos().all());
            assertEquals(
                    List.of(new TodoItem("second-session", "completed")),
                    resumedSecond.todos().all());
            assertTrue(Files.isRegularFile(storageHome.resolve("sessions/s1/todos.json")));
            assertTrue(Files.isRegularFile(storageHome.resolve("sessions/s2/todos.json")));
        } finally {
            resumedFirst.close();
            resumedSecond.close();
        }
    }

    @Test
    void sessionIdentityDeterminesTheSessionFolder() throws Exception {
        final var factory = factory();
        final var id = "s1a0e47e830a";
        final var runtime = factory.create("frontend-key", id, storageHome);
        try {
            runtime.todos().replace(List.of(new TodoItem("step", "pending")));
            assertTrue(Files.isRegularFile(
                    storageHome.resolve("sessions").resolve(id).resolve("todos.json")));
            assertFalse(Files.exists(storageHome.resolve("todos-frontend-key.json")));
        } finally {
            runtime.close();
        }
        final var resumed = factory.create("new-frontend-key", id, storageHome);
        try {
            assertEquals(1, resumed.todos().all().size());
        } finally {
            resumed.close();
        }
    }

    @Test
    void ordinaryRuntimesOwnSeparateScratchAndCleanOnlyTheirLeaf() throws Exception {
        final var factory = factory();
        final var first = factory.create("tab", "s1", storageHome);
        final var second = factory.create("tab", "s2", storageHome);
        final var firstScratch = first.sandbox().tempDir();
        final var secondScratch = second.sandbox().tempDir();
        try {
            assertFalse(firstScratch.equals(secondScratch));
            assertEquals(firstScratch.getParent(), secondScratch.getParent());
            final var firstFile = Files.writeString(firstScratch.resolve("private"), "first");
            final var secondFile = Files.writeString(secondScratch.resolve("private"), "second");
            first.sandbox().requireWrite(firstFile);
            second.sandbox().requireRead(secondFile);
            assertThrows(SecurityException.class, () -> first.sandbox().requireRead(secondFile));
            assertThrows(SecurityException.class, () -> first.sandbox().requireWrite(secondFile));
            first.close();
            first.close();
            assertFalse(Files.exists(firstScratch));
            assertEquals("second", Files.readString(secondFile));
            assertTrue(Files.isDirectory(storageHome));
        } finally {
            first.close();
            second.close();
        }
        assertFalse(Files.exists(secondScratch));
    }

    @Test
    void runtimeRequiresAnActualSessionIdentity() {
        assertThrows(IllegalArgumentException.class, () -> factory().create("tab", null, storageHome));
        assertThrows(IllegalArgumentException.class, () -> factory().create("tab", " ", storageHome));
    }

    @Test
    void chatSettingsArePerSessionAndSharedWithTheLoop() {
        final var factory = factory();
        final var first = factory.create("k1", "s1", storageHome);
        final var second = factory.create("k2", "s2", storageHome);

        assertSame(first.loop().chatSettings(), first.chatSettings(), "the runtime exposes the loop's settings");
        first.updateChatSettings(first.chatSettings().withModel("model-a"));
        assertEquals("model-a", first.chatSettings().model());
        assertNull(second.chatSettings().model(), "model selection of one tab must not leak to the other");
    }

    public static class SessionConfigurationModule extends ConfigurationTestModule {
        public SessionConfigurationModule() {
            super(Map.of(
                    "yca.storageHome", storageHome.toString(),
                    "yca.mode", "PLAN",
                    "yca.sandbox.enabled", "true",
                    "yca.sandbox.filesystem.allowRead", storageHome.resolve("project") + ",${tempdir}",
                    "yca.sandbox.filesystem.allowWrite", storageHome.resolve("project") + ",${tempdir}",
                    "yca.sandbox.filesystem.denyRead", "",
                    "yca.sandbox.filesystem.denyWrite", "",
                    "yca.sandbox.network.allowedDomains", "1.1.1.1:443"));
        }
    }
}
