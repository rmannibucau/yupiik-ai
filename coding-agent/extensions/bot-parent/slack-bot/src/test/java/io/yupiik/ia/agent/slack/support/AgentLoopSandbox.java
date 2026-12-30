/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.slack.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bot.runtime.model.AgentConfigurationDocument;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentLoop;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.agent.MemoryExtractor;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.codegraph.StructuralCodeGraph;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.context.ContextWindowCache;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.mcp.McpManager;
import io.yupiik.ia.agent.core.mcp.WebSearchManager;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.StatusReporter;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.todo.InMemoryTodoStore;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.builtin.WebSearchTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.slack.configuration.AgentSlackContextConfiguration;
import io.yupiik.ia.agent.slack.context.agent.SlackContextClient;
import io.yupiik.ia.agent.slack.context.agent.SlackContextTool;
import io.yupiik.ia.agent.slack.model.TaskStatus;
import io.yupiik.ia.agent.slack.service.Sandbox;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Runs the real core agent against the attempt's transient session store and Slack mailbox. */
public abstract class AgentLoopSandbox implements Sandbox {
    private final SlackDomainFixture fixture;
    private final CodingAgentConfiguration baseline;
    private final Consumer<String> assertNoCredentials;
    private final CompletableFuture<Void> completed = new CompletableFuture<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile Path directory;
    private volatile ScriptedInference inference;

    protected AgentLoopSandbox(
            final SlackDomainFixture fixture,
            final CodingAgentConfiguration baseline,
            final Consumer<String> assertNoCredentials) {
        this.fixture = fixture;
        this.baseline = baseline;
        this.assertNoCredentials = assertNoCredentials;
    }

    public CompletableFuture<Void> completed() {
        return completed;
    }

    public boolean stopped() {
        return stopped.get();
    }

    public Path directory() {
        return directory;
    }

    public int rounds() {
        return inference.rounds();
    }

    protected abstract Scenario scenario(String prompt, AgentConfigurationDocument document, JsonMapper json);

    protected abstract void verifyBeforePublication() throws IOException;

    @Override
    public int execute(final Path attempt, final String runtime, final String prompt, final Path temporaryDirectory) {
        directory = attempt;
        try {
            final var task = fixture.store.list().getFirst();
            assertEquals(TaskStatus.running, task.status());
            assertTrue(task.contextBearing());
            assertEquals(runtime, task.runtimeId());
            assertEquals(attempt.resolve("tmp"), temporaryDirectory);
            assertTrue(Files.isDirectory(temporaryDirectory));
            assertTrue(prompt.contains("slack_context"));
            final var document = fixture.json.fromString(
                    AgentConfigurationDocument.class, Files.readString(attempt.resolve("configuration.json")));
            final var context = (Map<?, ?>) document.configuration().get("slackContext");
            assertEquals(true, context.get("enabled"));
            assertEquals("/attempt/storage/slack-context", context.get("directory"));
            assertNoCredentials.accept(fixture.json.toString(document));
            final var home = attempt.resolve("storage");
            final var mailbox = home.resolve("slack-context");
            assertTrue(Files.isDirectory(mailbox));
            final var workdir = attempt.resolve("workspace");
            try (final var json = SlackJsonMapper.create()) {
                final var scenario = scenario(prompt, document, json);
                inference = scenario.inference();
                try (final var transport = inference.client();
                        final var http =
                                new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(transport))) {
                    final var answer = runAgent(
                            prompt, (String) context.get("channel"), home, workdir, mailbox, json, http, scenario);
                    Files.writeString(
                            attempt.resolve("output/result.json"),
                            fixture.json.toString(Map.of("taskId", task.id(), "summary", answer)));
                }
            }
            completed.complete(null);
            return 0;
        } catch (final Throwable failure) {
            completed.completeExceptionally(failure);
            throw new IllegalStateException("Assembled core agent failed", failure);
        }
    }

    private String runAgent(
            final String prompt,
            final String channel,
            final Path home,
            final Path workdir,
            final Path mailbox,
            final JsonMapper json,
            final ExtendedHttpClient http,
            final Scenario scenario)
            throws IOException {
        final var configuration = agentConfiguration(home, workdir);
        final var clock = Clock.systemUTC();
        final var providers = new ProviderManager(configuration, json);
        try (final var chat = new ChatClient(configuration, json, providers, clock, http)) {
            final var sessions = new FileSessionStore(configuration, json, clock);
            final var sessionId = sessions.create();
            final var permissions = new PermissionService(configuration, workdir);
            final var usage =
                    new UsageTracker(providers, chat, new ContextWindowCache(configuration, json, clock), clock);
            final var todos = new InMemoryTodoStore();
            final var events = new CopyOnWriteArrayList<AgentEvent>();
            final var emitter = new EventSender(new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    if (event instanceof AgentEvent agentEvent) {
                        events.add(agentEvent);
                    }
                }
            });
            final var agents = new AgentProvider(configuration);
            final var system = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    configuration,
                    null,
                    todos,
                    permissions,
                    agents,
                    providers,
                    null,
                    null,
                    null,
                    workdir);
            final var tool = new SlackContextTool(new SlackContextClient(
                    new AgentSlackContextConfiguration(true, mailbox.toString(), channel, 15), json));
            final var websearch = scenario.websearch() ? new WebSearchManager(json, configuration, http) : null;
            try (final var mcp = new McpManager(
                    configuration,
                    json,
                    websearch == null
                            ? List.of(tool)
                            : List.of(tool, new WebSearchTool(websearch, configuration, json)),
                    null,
                    null)) {
                final var loop = new AgentLoop(
                        new SubagentDeliveryBus(),
                        chat,
                        new ToolRegistry(mcp),
                        new ToolExecutionService(configuration, emitter, List.of()),
                        configuration,
                        permissions,
                        usage,
                        null,
                        new ContextManager(configuration, usage, null),
                        null,
                        sessions,
                        system,
                        new MemoryExtractor(
                                chat,
                                configuration,
                                providers,
                                null,
                                json,
                                null,
                                emitter,
                                clock,
                                usage,
                                sessionId,
                                null,
                                null,
                                null,
                                workdir),
                        new StatusReporter(),
                        emitter,
                        json,
                        new StructuralCodeGraph(configuration, List.of(), json, chat, providers, clock, null),
                        providers,
                        agents,
                        clock,
                        null,
                        todos,
                        null,
                        null,
                        workdir,
                        new DisabledSandbox(workdir));
                try {
                    final var answer = loop.run(prompt, "build", sessionId, List.of(), () -> false);
                    assertEquals(
                            scenario.answer(),
                            answer,
                            () -> "Core events: " + events + "; inference rounds=" + rounds());
                    assertEquals(answer, sessions.load(sessionId).getLast().content());
                    assertFalse(events.stream().anyMatch(AgentEvent.Error.class::isInstance));
                    assertEquals(scenario.rounds(), rounds());
                    scenario.verifyInference().run();
                    assertFalse(Files.exists(mailbox.resolve("request.json")));
                    assertFalse(Files.exists(mailbox.resolve("response.json")));
                    verifyBeforePublication();
                    // The tool result must be persisted, but only under the transient attempt.
                    try (final var files = Files.walk(home)) {
                        assertTrue(
                                files.filter(Files::isRegularFile).anyMatch(file -> {
                                    try {
                                        return Files.readString(file).contains(scenario.evidence());
                                    } catch (final IOException failure) {
                                        throw new UncheckedIOException(failure);
                                    }
                                }),
                                "Real file sessions must contain the tool result before attempt cleanup");
                    }
                    return answer;
                } finally {
                    loop.close();
                }
            } finally {
                if (websearch != null) {
                    websearch.close();
                }
            }
        }
    }

    private CodingAgentConfiguration agentConfiguration(final Path home, final Path workdir) {
        return new CodingAgentConfiguration(
                home.toString(),
                baseline.home(),
                workdir.toString(),
                workdir.toString(),
                baseline.provider(),
                baseline.model(),
                baseline.llm(),
                baseline.compaction(),
                baseline.pruning(),
                baseline.compression(),
                baseline.memory(),
                baseline.todos(),
                baseline.optimize(),
                baseline.permissions(),
                baseline.sandbox(),
                baseline.mcp(),
                baseline.mavenRepositoryKnowledge(),
                baseline.structuralCodeGraph(),
                baseline.sessions(),
                baseline.skills(),
                baseline.agents(),
                baseline.mode(),
                baseline.httpClient(),
                baseline.tools(),
                baseline.subagents(),
                baseline.schedulerThreads(),
                baseline.metrics(),
                baseline.maxLineLength(),
                baseline.resumeAliases(),
                baseline.slashcommands(),
                baseline.prompt(),
                baseline.labels(),
                baseline.logging(),
                baseline.hooks(),
                baseline.notifications(),
                baseline.secrets(),
                null,
                baseline.vault(),
                baseline.acp());
    }

    @Override
    public void stop(final String runtime) {
        stopped.set(true);
    }

    @Override
    public void close() {}

    public record Scenario(
            ScriptedInference inference,
            String answer,
            int rounds,
            String evidence,
            boolean websearch,
            Runnable verifyInference) {}
}
