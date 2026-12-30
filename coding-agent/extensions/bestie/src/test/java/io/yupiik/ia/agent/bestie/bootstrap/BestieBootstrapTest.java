/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.cli.internal.CliCommand;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.acp.AcpControls;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.session.AgentSessionService;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.RunShellFrontend;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellSession;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieBootstrapTest {
    @TempDir
    Path directory;

    @Test
    void foregroundTurnUsesTheSharedAcpProviderWithoutApiSettings() throws Exception {
        final var workdir = directory.toRealPath();
        final var peer = workdir.resolve("scripted-acp-peer.sh");
        final var trace = workdir.resolve("acp-trace");
        try (final var script = getClass().getResourceAsStream("scripted-acp-peer.sh")) {
            Files.copy(script, peer);
        }
        final var home = Files.createDirectory(directory.resolve("bestie"));
        final var acpClient =
                Map.of("id", "scripted-peer", "argv", List.of("/bin/sh", peer.toString(), trace.toString()));
        try (final var mapper = new JsonMapperImpl(List.of(), ignored -> Optional.empty())) {
            Files.writeString(
                    home.resolve("configuration.json"),
                    mapper.toString(Map.of("acp", Map.of("clients", List.of(acpClient)))));
        }
        try (final var container = container();
                final var sessions = container.lookup(AgentSessionService.class);
                final var store = container.lookup(FileSessionStore.class);
                final var runtimes = container.lookup(SessionRuntimeFactory.class);
                final var client = container.lookup(ChatClient.class);
                final var turns = container.lookup(TurnRunner.class);
                final var stdout = container.lookup(Stdout.class);
                final var stderr = container.lookup(Stderr.class)) {
            final var id = store.instance().createOwned();
            final var runtime = runtimes.instance().createForegroundConversation(id, workdir, client.instance(), null);
            try {
                assertTrue(sessions.instance().interactiveProviderIds().contains("scripted-peer"));
                assertTrue(sessions.instance().selectProvider(runtime, "scripted-peer", () -> false));
                assertEquals("scripted-peer", runtime.effectiveProviderId());
                assertTrue(runtime.acpControls().options().isEmpty());
                assertFalse(Files.exists(trace), "Selecting a provider must not launch its peer");

                final var frontend = new RunShellFrontend(
                        false, ToolOutputVisibility.HIDDEN, null, stdout.instance(), stderr.instance());
                final var env = new ShellEnv(
                        frontend,
                        null,
                        new ShellSession().sessionId(id).runtime(runtime),
                        new ConversationTranscript());
                assertTrue(turns.instance()
                        .submit(new TurnRunner.TurnRequest(
                                runtime.loop(),
                                env,
                                id,
                                null,
                                "Bestie foreground probe",
                                () -> fail("ACP must not enter the native turn path"),
                                () -> false))
                        .toCompletableFuture()
                        .get(10, TimeUnit.SECONDS));
                assertEquals(List.of("initialize", "session/new", "session/prompt"), Files.readAllLines(trace));
                final var engine = new AcpControls.Option(
                        "engine",
                        "model",
                        "Model",
                        "standard",
                        List.of(
                                new AcpControls.Choice("standard", "Peer Standard"),
                                new AcpControls.Choice("fast", "Peer Fast")));
                final var mode = new AcpControls.Option(
                        "mode", "mode", "Mode", "review", List.of(new AcpControls.Choice("review", "Review")));
                assertEquals(List.of(engine, mode), runtime.acpControls().options());

                runtime.setAcpOption("engine", "fast");
                assertEquals(
                        List.of(new AcpControls.Option("engine", "model", "Model", "fast", engine.choices()), mode),
                        runtime.acpControls().options());
                assertEquals(
                        List.of("initialize", "session/new", "session/prompt", "session/set_config_option"),
                        Files.readAllLines(trace));
                assertEquals(
                        List.of("Bestie foreground probe", "Scripted foreground reply"),
                        store.instance().load(id).stream().map(Message::content).toList());
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void configurationInspectionSeparatesImplementedComponentsFromReleaseQualification() {
        final var output = new ByteArrayOutputStream();
        try (final var container = container();
                final var service = container.lookup(BestieConfigurationService.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            new BestieConfigurationCommand(
                            new BestieConfigurationCommand.Conf(),
                            service.instance(),
                            new Stdout(stream),
                            mapper.instance())
                    .run();
            final var document = mapper.instance().fromString(Map.class, output.toString(StandardCharsets.UTF_8));
            assertEquals(false, document.get("runtimeIntegrated"));
            assertEquals(false, document.get("fullSchemaImplemented"));
            assertEquals(
                    List.of(
                            "fullScopeRuntime",
                            "independentProductionRouteQualification",
                            "joinedReleaseQualification"),
                    document.get("missingCapabilities"));
            assertFalse(Files.exists(directory.resolve("bestie/sessions")));
            assertFalse(Files.exists(directory.resolve("bestie/control")));
        }
    }

    @Test
    void capturesOriginalBaseAndPreservesNormalInvocationPrecedence() throws Exception {
        Files.writeString(
                directory.resolve("configuration.json"), "{\"provider\":{\"model\":\"base\",\"apiKey\":\"ref\"}}");
        Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(directory.resolve("bestie/configuration.json"), "{\"provider\":{\"model\":\"overlay\"}}");
        try (final var container = container("--provider-model", "invocation");
                final var configuration = container.lookup(Configuration.class);
                final var profile = container.lookup(BestieProductProfile.class);
                final var core = container.lookup(CodingAgentConfiguration.class)) {
            assertEquals(
                    directory.resolve("configuration.json"), profile.instance().baseConfiguration());
            assertEquals(
                    directory.resolve("bestie/configuration.json"),
                    profile.instance().overlay());
            assertEquals(
                    directory.resolve("bestie").toString(),
                    configuration.instance().get("yca.storageHome").orElseThrow());
            assertEquals(directory.resolve("bestie").toString(), core.instance().storageHome());
            assertEquals(
                    "invocation",
                    configuration.instance().get("yca.provider.model").orElseThrow());
            assertEquals(
                    "ref", configuration.instance().get("yca.provider.apiKey").orElseThrow());
            assertEquals(
                    "false",
                    configuration
                            .instance()
                            .get("yca.configuration.project.enabled")
                            .orElseThrow());
        }
        try (final var container = container();
                final var configuration = container.lookup(Configuration.class)) {
            assertEquals(
                    "overlay",
                    configuration.instance().get("yca.provider.model").orElseThrow());
        }
    }

    @Test
    void knowledgeIsolationIsComposedBeforeBindingWithoutReplacingTheSourceChain() throws Exception {
        final var unsafe = """
                {"memory":{"enabled":true,"automaticExtractionEnabled":true,"compactEnabled":true,"projectMemoryRoot":"/unsafe"},
             "skills":{"exclusiveRoots":false,"roots":["/unsafe"]}}
            """;
        Files.writeString(directory.resolve("configuration.json"), unsafe);
        Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(directory.resolve("bestie/configuration.json"), unsafe);
        try (final var container = container(
                        "--yca.memory.enabled",
                        "true",
                        "--yca.memory.automaticExtractionEnabled",
                        "true",
                        "--yca.memory.compactEnabled",
                        "true",
                        "--yca.memory.projectMemoryRoot",
                        "/invocation",
                        "--yca.skills.exclusiveRoots",
                        "false",
                        "--yca.skills.roots",
                        "/invocation");
                final var configuration = container.lookup(Configuration.class);
                final var typed = container.lookup(CodingAgentConfiguration.class)) {
            assertEquals(
                    "false",
                    configuration
                            .instance()
                            .get("yca.memory.automaticExtractionEnabled")
                            .orElseThrow());
            assertEquals(
                    "true",
                    configuration.instance().get("yca.skills.exclusiveRoots").orElseThrow());
            assertFalse(typed.instance().memory().enabled());
            assertFalse(typed.instance().memory().automaticExtractionEnabled());
            assertFalse(typed.instance().memory().compactEnabled());
            assertEquals(
                    directory.resolve("bestie/memory/projects").toString(),
                    typed.instance().memory().projectMemoryRoot());
            assertTrue(typed.instance().skills().exclusiveRoots());
            assertEquals(
                    List.of(directory.resolve("bestie/skills").toString()),
                    typed.instance().skills().roots());
        }
    }

    @Test
    void enablesCompactionWithoutSpeculationAndIgnoresProjectConfiguration() throws Exception {
        Files.createDirectory(directory.resolve(".yca"));
        Files.writeString(directory.resolve(".yca/configuration.json"), """
                {"compaction":{"enabled":false,"speculative":{"policy":"concurrent"}},
                 "structuralCodeGraph":{"enabled":true},"mavenRepositoryKnowledge":{"enabled":true},
                 "provider":{"model":"project-only"}}
                """);
        try (final var container = container("--yca.configuration.project.enabled", "true");
                final var configuration = container.lookup(Configuration.class);
                final var typed = container.lookup(CodingAgentConfiguration.class)) {
            final var core = typed.instance();
            assertTrue(core.compaction().enabled());
            assertFalse(new ContextManager(core, null, null).speculationEnabled());
            assertFalse(core.structuralCodeGraph().enabled());
            assertFalse(core.mavenRepositoryKnowledge().enabled());
            assertEquals(
                    "false",
                    configuration
                            .instance()
                            .get("yca.configuration.project.enabled")
                            .orElseThrow());
            assertNotEquals(
                    "project-only",
                    configuration.instance().get("yca.provider.model").orElse(null));
        }
    }

    @Test
    void allowsTrustedOverridesOfDefaultsButNotOfTheSpeculationPolicy() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), """
                {"structuralCodeGraph":{"enabled":true}}
                """);
        Files.createDirectory(directory.resolve("bestie"));
        Files.writeString(directory.resolve("bestie/configuration.json"), """
                {"mavenRepositoryKnowledge":{"enabled":true},"compaction":{"speculative":{"policy":"concurrent"}}}
                """);
        try (final var container = container("--yca.compaction.speculative.policy", "concurrent");
                final var typed = container.lookup(CodingAgentConfiguration.class)) {
            final var core = typed.instance();
            assertTrue(core.compaction().enabled());
            assertFalse(core.compaction().resolvedSpeculative().concurrent());
            assertFalse(new ContextManager(core, null, null).speculationEnabled());
            assertTrue(core.structuralCodeGraph().enabled());
            assertTrue(core.mavenRepositoryKnowledge().enabled());
        }
        try (final var container = container("--yca.compaction.enabled", "false");
                final var typed = container.lookup(CodingAgentConfiguration.class)) {
            assertFalse(typed.instance().compaction().enabled());
        }
    }

    @Test
    void editsRequireNewRuntimeConstruction() throws Exception {
        try (final var container = container();
                final var configuration = container.lookup(Configuration.class);
                final var service = container.lookup(BestieConfigurationService.class)) {
            // Materialize the current source before editing. Running services remain immutable.
            assertTrue(configuration.instance().get("yca.provider.model").isEmpty());
            service.instance()
                    .importOverlay(
                            service.instance().resolve().snapshot().revision(),
                            "{\"provider\":{\"model\":\"new-model\"}}");
            assertTrue(configuration.instance().get("yca.provider.model").isEmpty());
        }
        try (final var container = container();
                final var configuration = container.lookup(Configuration.class)) {
            assertEquals(
                    "new-model",
                    configuration.instance().get("yca.provider.model").orElseThrow());
        }
    }

    @Test
    void explicitHomeIsIndependentAndCannotBecomeItsOwnBase() {
        final var profile = BestieProductProfile.resolve(Configuration.of(Map.of(
                "yca.storageHome", directory.resolve("coding").toString(),
                "yca.bestie.home", directory.resolve("personal").toString())));
        assertEquals(directory.resolve("coding/configuration.json"), profile.baseConfiguration());
        assertEquals(directory.resolve("personal/configuration.json"), profile.overlay());
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieProductProfile.resolve(Configuration.of(
                        Map.of("yca.storageHome", directory.toString(), "yca.bestie.home", directory.toString()))));
    }

    @Test
    void bareAndExplicitHelpUseStandardFusionUsageWithoutDispatchingACommand() {
        for (final var command :
                List.of(List.<String>of(), List.of("--help"), List.of("help"), List.of("bestie", "--help"))) {
            final var bootstrap = arguments();
            try (final var container = ConfiguringContainer.of()
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(bootstrap)))
                            .register(new ProvidedInstanceBean<>(
                                    DefaultScoped.class, Args.class, () -> new Args(command)))
                            .start();
                    final var awaiter = container.lookup(CliAwaiter.class)) {
                final var usage = assertThrows(
                        IllegalArgumentException.class, () -> awaiter.instance().await());
                assertTrue(usage.getMessage().contains("bestie"));
                assertTrue(awaiter.instance().usage().contains("activity"));
                assertFalse(Files.exists(directory.resolve("bestie/sessions")));
            }
        }
    }

    @Test
    void fusionDiscoveryBindsTypedServicesAndRetainsDependencyCommands() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), "{\"provider\":{\"model\":\"inherited\"}}");
        try (final var container = container();
                final var configuration = container.lookup(Configuration.class);
                final var typed = container.lookup(CodingAgentConfiguration.class);
                final var service = container.lookup(BestieConfigurationService.class);
                final var commands = container.lookups(CliCommand.class)) {
            assertEquals(
                    directory.resolve("bestie").toString(), typed.instance().storageHome());
            assertEquals(
                    "inherited",
                    configuration.instance().get("yca.provider.model").orElseThrow());
            assertEquals(
                    directory.resolve("configuration.json").toString(),
                    service.instance().resolve().snapshot().origins().get("provider.model"));
            final var paths = commands.instance().stream()
                    .map(command -> String.join(" ", command.path()))
                    .sorted()
                    .toList();
            assertTrue(paths.containsAll(List.of(
                    "bestie activity",
                    "bestie automation preview",
                    "bestie backup create",
                    "bestie backup list",
                    "bestie backup repair",
                    "bestie cli",
                    "bestie config export",
                    "bestie config import",
                    "bestie config wizard",
                    "bestie configuration",
                    "bestie controller",
                    "bestie inbox acknowledge",
                    "bestie inbox deliver",
                    "bestie inbox list",
                    "bestie learn",
                    "bestie learning consent",
                    "bestie learning status",
                    "bestie management",
                    "bestie reports serve",
                    "bestie runs acknowledge-effects",
                    "bestie runs list",
                    "bestie runs reconcile",
                    "bestie serve",
                    "bestie service control",
                    "bestie service generate",
                    "bestie service install",
                    "bestie service remove",
                    "bestie status",
                    "bestie tasks execution-policy",
                    "bestie tasks list",
                    "bestie tui",
                    "bestie worker")));
            assertTrue(paths.contains("run"));
            assertTrue(Files.isDirectory(directory.resolve("scratch")));
            assertFalse(typed.instance().memory().automaticExtractionEnabled());
            assertFalse(typed.instance().memory().compactEnabled());
            assertTrue(typed.instance().skills().exclusiveRoots());
            assertFalse(Files.exists(directory.resolve("sessions")));
        }
    }

    @Test
    void missingMandatorySourceFailsClosedBeforeProvisioningScratch() {
        final var args = arguments();
        assertThrows(RuntimeException.class, () -> {
            try (final var container = ConfiguringContainer.of()
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean.type() != BestieRuntimeConstraintConfigurationSource.class;
                        }
                    })
                    .start()) {
                fail("Startup unexpectedly accepted unconstrained configuration: " + container);
            }
        });
        assertFalse(Files.exists(directory.resolve("scratch")));
    }

    @Test
    void dependencyStartListenersRunWithoutBlanketFiltering() {
        final var invoked = new AtomicBoolean();
        final var args = arguments();
        try (final var container = ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new FusionModule() {
                    @Override
                    public Stream<FusionListener<?>> listeners() {
                        return Stream.of(new FusionListener<Start>() {
                            @Override
                            public Class<Start> eventType() {
                                return Start.class;
                            }

                            @Override
                            public void onEvent(final RuntimeContainer runtime, final Start event) {
                                invoked.set(true);
                            }
                        });
                    }
                })
                .start()) {
            assertNotNull(container);
            assertTrue(invoked.get());
            assertTrue(Files.isDirectory(directory.resolve("scratch")));
        }
    }

    private RuntimeContainer container(final String... options) {
        final var args = arguments(options);
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .start();
    }

    private List<String> arguments(final String... options) {
        final var args = new ArrayList<>(List.of(
                "bestie",
                "configuration",
                "--storageHome",
                directory.toString(),
                "--bestie-execution-tempRoot",
                directory.resolve("scratch").toString(),
                "--yca.workingDir",
                directory.toString()));
        args.addAll(List.of(options));
        return args;
    }
}
