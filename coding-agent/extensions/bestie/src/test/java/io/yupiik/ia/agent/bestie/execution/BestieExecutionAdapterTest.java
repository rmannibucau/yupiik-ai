/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.execution;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.bestie.configuration.BestieConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieExecutionConfiguration;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxHelperConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxMacOsConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieExecutionAdapterTest {
    @TempDir
    Path root;

    private BestieExecutionAdapter adapter;
    private Path home;
    private Path workspace;
    private Path task;

    @BeforeEach
    void setup() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        root = root.toRealPath();
        adapter = new BestieExecutionAdapter(
                new BestieScratch(new BestieConfiguration(BestieExecutionConfiguration.scratchOnly(
                        root.resolve("private-attempts").toString()))));
        home = Files.createDirectory(root.resolve("controller-home"));
        workspace = Files.createDirectories(home.resolve("tasks/review/workspace"));
        task = Files.createDirectory(root.resolve("task-directory"));
        Files.createDirectories(home.resolve("state"));
        Files.createDirectories(home.resolve("knowledge"));
        Files.createDirectories(home.resolve("tasks/other/workspace"));
    }

    @Test
    void firstStartupScopesScratchAndPermitsBoundGitWithoutOrdinaryRootGrants() throws Exception {
        final var scope = prepare(null, AgentMode.BUILD, true);
        assertTrue(Files.isDirectory(scope.policy().scratch()));
        assertEquals(task, scope.policy().taskDirectory());
        assertNotEquals(SessionSandbox.tempDirFor(task), scope.policy().scratch());
        try (final var sandbox = new SessionSandbox(scope.root(), permissions(), scope.policy())) {
            sandbox.requireWrite(workspace.resolve(".git/config"));
            sandbox.requireWrite(scope.policy().scratch().resolve("file"));
            sandbox.requireWrite(task.resolve("file"));
            for (final var denied : List.of(
                    home.resolve("state"),
                    home.resolve("knowledge"),
                    home.resolve("tasks/other/workspace"),
                    scope.policy().scratch().getParent(),
                    Path.of("/tmp/yca-work/ordinary"))) {
                assertThrows(SecurityException.class, () -> sandbox.requireRead(denied), denied.toString());
                assertThrows(SecurityException.class, () -> sandbox.requireWrite(denied), denied.toString());
            }
            final var second = prepare(null, AgentMode.BUILD, true);
            assertNotEquals(scope.policy().scratch(), second.policy().scratch());
            assertThrows(
                    SecurityException.class,
                    () -> sandbox.requireRead(second.policy().scratch()));
            Files.createDirectory(home.resolve("future-controller-tree"));
            assertThrows(SecurityException.class, () -> sandbox.requireRead(home.resolve("future-controller-tree")));
        }
        assertTrue(Files.exists(workspace), "closing never cleans reusable workspaces");
        assertTrue(Files.exists(scope.policy().scratch()), "scratch retains evidence until termination is qualified");
    }

    @Test
    void invalidControllerRootsDoNotAllocateScratch() {
        assertThrows(
                IllegalArgumentException.class,
                () -> adapter.prepare(
                        new BestieExecutionAdapter.BackendSettings(
                                backend().helper(), backend().macOs(), List.of()),
                        null,
                        List.of(),
                        "invalid",
                        AgentMode.BUILD,
                        task,
                        workspace,
                        Set.of("read"),
                        List.of(),
                        List.of(),
                        false));
        assertFalse(Files.exists(root.resolve("private-attempts")));
    }

    @Test
    void rejectedPreparationCleansOnlyItsUnownedScratch() throws Exception {
        final var admitted = prepare(null, AgentMode.BUILD, true);
        final var evidence = Files.writeString(admitted.policy().scratch().resolve("evidence"), "retain");
        final var owner = new SandboxFilesystemConfiguration(
                List.of("${projectdir}", "${workdir}", "${tempdir}"),
                List.of("${projectdir}", "${workdir}", "${tempdir}"),
                List.of(),
                List.of("${tempdir}"));

        for (var attempt = 0; attempt < 3; attempt++) {
            assertThrows(TaskSandboxDeniedException.class, () -> prepare(owner, AgentMode.BUILD, true));
            try (final var scopes = Files.list(root.resolve("private-attempts"))) {
                assertEquals(List.of(admitted.policy().scratch()), scopes.toList());
            }
            assertEquals("retain", Files.readString(evidence));
        }
    }

    @Test
    void explicitOwnerHomeGitAndScratchDenialsAreNeverRewritten() {
        for (final var denial : List.of(home.toString(), "${projectdir}/.git", "${tempdir}")) {
            final var owner = new SandboxFilesystemConfiguration(
                    List.of("${projectdir}", "${workdir}", "${tempdir}"),
                    List.of("${projectdir}", "${workdir}", "${tempdir}"),
                    List.of(),
                    List.of(denial));
            assertThrows(TaskSandboxDeniedException.class, () -> prepare(owner, AgentMode.BUILD, true), denial);
        }
    }

    @Test
    void ordinaryLiteralRootDoesNotMatchHyphenatedBestieSiblingAndEmptyWriteNarrowingIsReal() {
        final var owner = new SandboxFilesystemConfiguration(
                List.of("${projectdir}", "${workdir}"), List.of(), List.of(), List.of("/tmp/yca-work"));
        final var scope = prepare(owner, AgentMode.BUILD, false);
        try (final var sandbox = new SessionSandbox(scope.root(), permissions(), scope.policy())) {
            sandbox.requireWrite(scope.policy().scratch().resolve("file"));
            assertThrows(TaskSandboxDeniedException.class, () -> sandbox.requireWrite(workspace.resolve("file")));
        }
    }

    @Test
    void optionalTaskRestrictionsNarrowFilesystemToolsAndNetwork() {
        final var restricted = restricted(new TaskDefinition.Restrictions(
                List.of("read"),
                List.of(),
                List.of(),
                new TaskDefinition.Filesystem(null, List.of(), List.of(), List.of()),
                new TaskDefinition.Network(List.of()),
                null,
                null));
        assertEquals(Set.of("read"), restricted.policy().tools());
        assertEquals(List.of(), restricted.policy().allowedDomains());
        try (final var sandbox = new SessionSandbox(restricted.root(), permissions(), restricted.policy())) {
            sandbox.requireRead(workspace);
            sandbox.requireWrite(restricted.policy().scratch().resolve("bookkeeping"));
            assertThrows(SecurityException.class, () -> sandbox.requireWrite(workspace.resolve("file")));
        }
        final var inherited = restricted(new TaskDefinition.Restrictions(null, null, null, null, null, null, null));
        assertEquals(Set.of("read", "bash"), inherited.policy().tools());
        assertEquals(List.of("example.org:443"), inherited.policy().allowedDomains());
        assertThrows(
                IllegalArgumentException.class,
                () -> restricted(
                        new TaskDefinition.Restrictions(List.of("write_file"), null, null, null, null, null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> restricted(
                        new TaskDefinition.Restrictions(null, List.of("mcp:any"), null, null, null, null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> restricted(
                        new TaskDefinition.Restrictions(null, null, List.of("secret"), null, null, null, null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> restricted(new TaskDefinition.Restrictions(
                        null, null, null, null, new TaskDefinition.Network(List.of("other.org:443")), null, null)));
    }

    private BestieExecutionAdapter.TaskScope restricted(final TaskDefinition.Restrictions restrictions) {
        return adapter.prepare(
                new BestieExecutionAdapter.BackendSettings(
                        backend().helper(), backend().macOs(), List.of("example.org:443")),
                null,
                List.of(home),
                "restricted",
                AgentMode.BUILD,
                task,
                workspace,
                Set.of("read", "bash"),
                List.of(),
                List.of("example.org:443"),
                false,
                restrictions);
    }

    @Test
    void planRejectsRepositoryControlAndWorkspaceWrites() {
        assertThrows(TaskSandboxDeniedException.class, () -> prepare(null, AgentMode.PLAN, true));
        final var scope = prepare(null, AgentMode.PLAN, false);
        try (final var sandbox = new SessionSandbox(scope.root(), permissions(), scope.policy())) {
            sandbox.requireRead(workspace);
            assertThrows(TaskSandboxDeniedException.class, () -> sandbox.requireWrite(workspace.resolve("file")));
            sandbox.requireWrite(scope.policy().scratch().resolve("bookkeeping"));
        }
    }

    private BestieExecutionAdapter.TaskScope prepare(
            final SandboxFilesystemConfiguration owner, final AgentMode mode, final boolean git) {
        return adapter.prepare(
                new BestieExecutionAdapter.BackendSettings(
                        backend().helper(),
                        backend().macOs(),
                        backend().network().allowedDomains()),
                owner,
                List.of(home),
                "attempt",
                mode,
                task,
                workspace,
                Set.of("read", "bash"),
                List.of(),
                List.of(),
                git);
    }

    private PermissionService permissions() {
        return new PermissionService(workspace) {};
    }

    private SandboxConfiguration backend() {
        return new SandboxConfiguration(
                false,
                new SandboxHelperConfiguration("unused-helper"),
                new SandboxFilesystemConfiguration(List.of(), List.of(), List.of(), List.of("${projectdir}/.git")),
                new SandboxNetworkConfiguration(List.of()),
                List.of("mcp:any"),
                new SandboxMacOsConfiguration(false),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
    }
}
