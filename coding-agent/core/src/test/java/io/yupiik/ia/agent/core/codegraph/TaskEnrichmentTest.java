/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.codegraph;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.maven.TaskMavenKnowledgeTool;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.ToolContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class TaskEnrichmentTest {
    @TempDir
    private Path root;

    @Test
    void graphIsLazyAndUsesOnlyPermittedJavaFiles() throws Exception {
        assumeTrue(TaskCodeResolveTool.supported());
        withScope((workspace, sandbox, context) -> {
            final var tool = new TaskCodeResolveTool(sandbox.taskPolicy());
            Files.writeString(
                    workspace.resolve("Api.java"), "package example; interface Api {} class Impl implements Api {}");
            Files.writeString(workspace.resolve("Denied.java"), "package example; class Denied implements Api {}");
            Files.createSymbolicLink(
                    workspace.resolve("Link.java"),
                    Files.writeString(
                            root.resolve("Outside.java"), "package example; class Outside implements Api {}"));
            final var args = Map.<String, Object>of("symbol", "example.Api", "relation", "implements");
            final var result = tool.execute(args, context);
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("example.Impl"), result.output());
            assertFalse(result.output().contains("example.Denied"), result.output());
            assertFalse(result.output().contains("example.Outside"), result.output());
            Files.delete(workspace.resolve("Api.java"));
            assertFalse(tool.execute(args, context).output().contains("example.Impl"));
            assertFalse(Files.exists(workspace.resolve(".yca")));
            assertThrows(SecurityException.class, () -> tool.execute(args, ToolContext.empty(workspace, sandbox)));
        });
    }

    @Test
    void mavenReadsOnlyDeclaredLiteralWorkspaceSidecars() throws Exception {
        withScope((workspace, sandbox, context) -> {
            final var tool = new TaskMavenKnowledgeTool(sandbox.taskPolicy());
            final var repo = Files.createDirectories(workspace.resolve(".m2/repository/example/library/1"));
            final var sidecar = Files.writeString(repo.resolve("library-1-knowledge-index.md"), "known API");
            final var dependency = "<dependency><groupId>example</groupId><artifactId>library</artifactId>"
                    + "<version>1</version></dependency>";
            final var pom = workspace.resolve("pom.xml");
            final var args = Map.<String, Object>of("gav", "example:library:1");
            Files.writeString(
                    pom,
                    "<project><dependencyManagement><dependencies>" + dependency
                            + "</dependencies></dependencyManagement></project>");
            assertFalse(tool.execute(args, context).success());
            Files.writeString(pom, "<project><dependencies>" + dependency + "</dependencies></project>");
            final var result = tool.execute(args, context);
            assertTrue(result.success(), result.output());
            assertTrue(result.output().contains("known API"), result.output());
            assertFalse(tool.execute(Map.of("gav", "example:library:1", "file", "../private"), context)
                    .success());
            Files.writeString(
                    pom,
                    "<!DOCTYPE project SYSTEM 'file:///unreadable'><project><dependencies>" + dependency
                            + "</dependencies></project>");
            assertFalse(tool.execute(args, context).success());
            Files.writeString(pom, "<project><dependencies>" + dependency + "</dependencies></project>");
            Files.delete(sidecar);
            Files.createSymbolicLink(sidecar, Files.writeString(root.resolve("outside.md"), "outside"));
            assertFalse(tool.execute(args, context).success());
        });
    }

    private void withScope(final Scenario scenario) throws Exception {
        final var workspace = Files.createDirectory(root.resolve("workspace")).toRealPath();
        final var scratch = Files.createTempDirectory(Files.createDirectory(root.resolve("scopes")), "scope-");
        final var policy = new TaskSandboxPolicy(
                "task-session",
                AgentMode.BUILD,
                Files.createDirectory(root.resolve("task")).toRealPath(),
                workspace,
                scratch.toRealPath(),
                Set.of(TaskCodeResolveTool.NAME, TaskMavenKnowledgeTool.NAME),
                List.of(new SandboxFilesystemConfiguration(
                        List.of(workspace.toString()),
                        List.of(),
                        List.of(workspace.resolve("Denied.java").toString()),
                        List.of())),
                List.of(),
                false);
        try (final var container = ConfiguringContainer.of()
                        .register(new Module(workspace))
                        .start();
                final var instance = container.lookup(CodingAgentConfiguration.class)) {
            final var configuration = instance.instance();
            final var permissions = new PermissionService(configuration, null, null, workspace);
            try (final var sandbox =
                    new SessionSandbox(configuration.sandbox().withEnabled(true), permissions, policy)) {
                scenario.run(
                        workspace,
                        sandbox,
                        new ToolContext(
                                policy.scopeId(),
                                null,
                                null,
                                permissions,
                                null,
                                null,
                                null,
                                null,
                                null,
                                Cancellations.NEVER,
                                null,
                                Cancellations.NEVER,
                                workspace,
                                sandbox));
            }
        }
    }

    private interface Scenario {
        void run(Path workspace, SessionSandbox sandbox, ToolContext context) throws Exception;
    }

    private static final class Module extends ConfigurationTestModule {
        private Module(final Path root) {
            super(Map.of(
                    "yca.workingDir",
                    root.toString(),
                    "yca.storageHome",
                    root.resolve("storage").toString()));
        }
    }
}
