/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.DelegatingBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionRejection;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerComposition;
import io.yupiik.ia.agent.bestie.runtime.WorkerRouteQualification;
import io.yupiik.ia.agent.bestie.runtime.WorkerSessionPin;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Production composition and model-free admission/preflight, never a child or provider send. */
class BestieWorkerProducerChildControlsTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @CsvSource({
        "generated,spawn_subagent", "generated,check_subagents", "generated,list_subagent_options",
        "direct,spawn_subagent", "direct,check_subagents", "direct,list_subagent_options",
        "subclass,spawn_subagent", "subclass,check_subagents", "subclass,list_subagent_options",
        "named,spawn_subagent", "named,check_subagents", "named,list_subagent_options",
        "missing,spawn_subagent", "missing,check_subagents", "missing,list_subagent_options",
        "unpinned,spawn_subagent", "unpinned,check_subagents", "unpinned,list_subagent_options"
    })
    void productionCompositionOnlyMaterializesTrustedDiscoveredControls(final String kind, final String name)
            throws Exception {
        Files.createDirectory(root.resolve("project"));
        final var tools = "unpinned".equals(kind) ? "[]" : "[\"" + name + "\"]";
        Files.writeString(root.resolve("configuration.json"), """
            {"mode":"BUILD","agents":[{"name":"reviewer","prompt":"Inspect tests.","tools":%s}],
             "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
             "tools":{"parallelReadonly":false},
             "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
               "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024,
               "usageEnabled":false}]},
             "bestie":{"execution":{"dailyLimits":{"timezone":"UTC","maxRequests":10,
               "maxInputTokens":1280000,"maxOutputTokens":40960}},
              "projects":{"project":{"path":"%s/project"}},
              "knowledge":{"defaultDataPolicy":"private"},"dataPolicies":{"private":{"allowedModelRefs":["$p/m"]}},
              "executionPolicies":{"controls":{"tools":%s}},
              "tasks":{"review":{"name":"Review","agent":"reviewer","project":"project",
                "workspace":{"path":"%s/project"},"prompt":"Inspect tests.","executionPolicy":"controls",
                "mode":"BUILD","modelRef":"$p/m","restrictions":{"tools":%s},
                "limits":{"maxDuration":"PT1H","maxInvocationDuration":"PT5M","maxModelRoundsPerInvocation":2,
                  "maxRequests":4,"maxInputTokens":128000,"maxOutputTokens":4096,"maxToolCalls":4,
                  "maxResultBytes":65536,"maxArtifactBytes":65536}}}}}
            """.formatted(tools, root, tools, root, tools));
        final var proxyResolutions = new AtomicInteger();
        final var args = List.of(
                "bestie",
                "management",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class,
                                WorkerRouteQualification.class,
                                () -> (provider, request, flavor, body) -> {
                                    throw new AssertionError("Preflight must never send or qualify a provider request");
                                }))
                        .register(new FusionModule() {
                            @Override
                            public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                return (runtime, bean) -> {
                                    if (bean.type() == ChatClient.class) {
                                        return new ProvidedInstanceBean<>(
                                                DefaultScoped.class, ChatClient.class, () -> new ChatClient() {});
                                    }
                                    if (bean.type() == SpawnSubagentTool.class
                                            || bean.type() == CheckSubagentsTool.class
                                            || bean.type() == ListSubagentOptionsTool.class) {
                                        if ("generated".equals(kind) || "unpinned".equals(kind)) {
                                            return countResolution(bean, proxyResolutions);
                                        }
                                        // No generated wrapper here: arbitrary subclasses and same-name
                                        // extensions must remain untrusted, not be rebuilt by their name.
                                        return new ProvidedInstanceBean<>(
                                                DefaultScoped.class,
                                                EmbeddedTool.class,
                                                () -> replacement(
                                                        kind,
                                                        bean.type() == SpawnSubagentTool.class
                                                                ? "spawn_subagent"
                                                                : bean.type() == CheckSubagentsTool.class
                                                                        ? "check_subagents"
                                                                        : "list_subagent_options"));
                                    }
                                    return bean;
                                };
                            }
                        })
                        .start();
                final var authority = container.lookup(AdmissionAuthority.class);
                final var catalog = container.lookup(ConfigurationCatalog.class);
                final var workers = container.lookup(BestieWorkerComposition.class);
                final var mapper = container.lookup(JsonMapper.class)) {
            final var definitions = catalog.instance().get();
            final var task = definitions.tasks().get("review").definition();
            if (List.of("subclass", "named", "missing").contains(kind)) {
                assertEquals(
                        AdmissionRejection.Reason.WORKER_NOT_QUALIFIED,
                        assertThrows(
                                        AdmissionRejection.class,
                                        () -> authority.instance().authorize(definitions, "review", task, Map.of()))
                                .reason());
            } else {
                final var pin = authority.instance().authorize(definitions, "review", task, Map.of());
                assertEquals(
                        "unpinned".equals(kind) ? List.of() : List.of(name),
                        mapper.instance()
                                .fromString(
                                        WorkerSessionPin.class, pin.content().get(WorkerSessionPin.KEY))
                                .tools());
                final var spec = new CoordinatorModels.RunSpec(
                        "review",
                        "invocation",
                        definitions.revision(),
                        task,
                        Map.of(),
                        pin.content(),
                        pin.claims(),
                        "2026-11-28T00:00:00Z",
                        null,
                        "agent-task",
                        null);
                authority.instance().revalidate(spec);
                assertNotNull(workers.instance().qualify(spec));
                // Discovery is not a grant. Even another globally discovered builtin cannot be
                // introduced into the admitted pin, including when the task selected no tools.
                final var content = new HashMap<>(pin.content());
                final var encoded = content.get(WorkerSessionPin.KEY);
                for (final var extra : List.of(
                        name,
                        "read",
                        "bash",
                        "spawn_subagent",
                        "check_subagents",
                        "list_subagent_options",
                        "unknown_control")) {
                    if (!"unpinned".equals(kind) && extra.equals(name)) {
                        continue;
                    }
                    final var selected = "unpinned".equals(kind) ? "[]" : "[\"" + name + "\"]";
                    final var changed = encoded.replace("\"tools\":" + selected, "\"tools\":[\"" + extra + "\"]");
                    assertNotEquals(encoded, changed);
                    content.put(WorkerSessionPin.KEY, changed);
                    final var forged = new CoordinatorModels.RunSpec(
                            "review",
                            "invocation",
                            definitions.revision(),
                            task,
                            Map.of(),
                            content,
                            pin.claims(),
                            "2026-11-28T00:00:00Z",
                            null,
                            "agent-task",
                            null);
                    assertTrue(assertThrows(
                                    IllegalArgumentException.class,
                                    () -> workers.instance().qualify(forged))
                            .getMessage()
                            .contains("exact tool/integration/credential ceiling"));
                }
                // Preflight calls tool names. A retained generated proxy would resolve its original
                // builtin here; zero resolutions proves composition used direct replacements instead.
                assertEquals(0, proxyResolutions.get());
            }
            assertFalse(Files.exists(root.resolve("bestie/sessions")));
            assertFalse(Files.exists(root.resolve("bestie/control")));
        }
    }

    private <T> FusionBean<T> countResolution(final FusionBean<T> bean, final AtomicInteger resolutions) {
        return new DelegatingBean<>(bean) {
            @Override
            public T create(final RuntimeContainer container, final List<Instance<?>> dependents) {
                resolutions.incrementAndGet();
                return super.create(container, dependents);
            }
        };
    }

    private EmbeddedTool replacement(final String kind, final String name) {
        if ("direct".equals(kind)) {
            return switch (name) {
                case "spawn_subagent" -> new SpawnSubagentTool(null, null, null, null, null, null, null);
                case "check_subagents" -> new CheckSubagentsTool(null, null);
                case "list_subagent_options" -> new ListSubagentOptionsTool(null, null, null, null, null);
                default -> throw new IllegalArgumentException(name);
            };
        }
        if ("subclass".equals(kind)) {
            return switch (name) {
                case "spawn_subagent" -> new SpawnSubagentTool(null, null, null, null, null, null, null) {};
                case "check_subagents" -> new CheckSubagentsTool(null, null) {};
                case "list_subagent_options" -> new ListSubagentOptionsTool(null, null, null, null, null) {};
                default -> throw new IllegalArgumentException(name);
            };
        }
        return new NamedTool("missing".equals(kind) ? "extension_" + name : name);
    }

    private record NamedTool(String name) implements EmbeddedTool {
        @Override
        public String description(final Path workdir) {
            return "Untrusted extension";
        }

        @Override
        public ToolCategory category() {
            return ToolCategory.READ;
        }

        @Override
        public Map<String, Object> schema() {
            return Map.of("type", "object");
        }

        @Override
        public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
            throw new AssertionError("Preflight must not execute tools");
        }
    }
}
