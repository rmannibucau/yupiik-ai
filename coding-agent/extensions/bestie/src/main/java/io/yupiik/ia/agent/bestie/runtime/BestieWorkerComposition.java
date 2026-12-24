/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.worker.WorkerControl;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.bestie.worker.WorkerRuntime;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Worker-only composition. Construct lazily after authenticated registration, with the same trusted
 * configuration used by admission. Owns no container, service, client or canonical adapter lifecycle.
 * A fresh factory is constructed per invocation; the factory owns its task client and session.
 */
public final class BestieWorkerComposition implements WorkerRuntime {
    public static final String POLICY_PIN_KEY = "bestie.worker-knowledge-policy.v1";
    private final SessionRuntimeFactory sessions;
    private final ChatClient client;
    private final CodingAgentConfiguration configuration;
    private final ProviderManager providers;
    private final BestieScratch scratch;
    private final List<EmbeddedTool> tools;
    private final JsonMapper mapper;
    private final BestieKnowledgeService knowledge;
    private final BestieKnowledgeAdapter adapter;
    private final BestieTaskSessions taskSessions;
    private final WorkerRouteQualification qualification;
    private final BestieWorkerCredentials credentials;
    private final AtomicBoolean executed = new AtomicBoolean();

    public BestieWorkerComposition(
            final SessionRuntimeFactory sessions,
            final ChatClient client,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieScratch scratch,
            final List<EmbeddedTool> tools,
            final JsonMapper mapper,
            final BestieKnowledgeService knowledge,
            final BestieKnowledgeAdapter adapter,
            final BestieTaskSessions taskSessions) {
        this(
                sessions,
                client,
                configuration,
                providers,
                scratch,
                tools,
                mapper,
                knowledge,
                adapter,
                taskSessions,
                null);
    }

    public BestieWorkerComposition(
            final SessionRuntimeFactory sessions,
            final ChatClient client,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieScratch scratch,
            final List<EmbeddedTool> tools,
            final JsonMapper mapper,
            final BestieKnowledgeService knowledge,
            final BestieKnowledgeAdapter adapter,
            final BestieTaskSessions taskSessions,
            final WorkerRouteQualification qualification) {
        this(
                sessions,
                client,
                configuration,
                providers,
                scratch,
                tools,
                mapper,
                knowledge,
                adapter,
                taskSessions,
                qualification,
                BestieWorkerCredentials.unavailable(mapper));
    }

    public BestieWorkerComposition(
            final SessionRuntimeFactory sessions,
            final ChatClient client,
            final CodingAgentConfiguration configuration,
            final ProviderManager providers,
            final BestieScratch scratch,
            final List<EmbeddedTool> tools,
            final JsonMapper mapper,
            final BestieKnowledgeService knowledge,
            final BestieKnowledgeAdapter adapter,
            final BestieTaskSessions taskSessions,
            final WorkerRouteQualification qualification,
            final BestieWorkerCredentials credentials) {
        this.sessions = Objects.requireNonNull(sessions);
        this.client = Objects.requireNonNull(client);
        this.configuration = Objects.requireNonNull(configuration);
        this.providers = Objects.requireNonNull(providers);
        this.scratch = Objects.requireNonNull(scratch);
        this.tools = List.copyOf(tools);
        this.mapper = Objects.requireNonNull(mapper);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.adapter = Objects.requireNonNull(adapter);
        this.taskSessions = Objects.requireNonNull(taskSessions);
        this.qualification = qualification;
        this.credentials = Objects.requireNonNull(credentials);
    }

    /** Model-free; also used by admission so the worker cannot silently use a weaker adapter. */
    public BestieWorkerSessionFactory qualify(final RunSpec spec) {
        final var factory = sessionFactory(spec);
        factory.preflight(spec);
        return factory;
    }

    /** Recheck retained authority against live dependencies without probing command-backend health. */
    public void revalidateAuthority(final RunSpec spec) {
        sessionFactory(spec).revalidateAuthority(spec);
    }

    private BestieWorkerSessionFactory sessionFactory(final RunSpec spec) {
        final var pin = mapper.fromString(WorkerSessionPin.class, required(spec, WorkerSessionPin.KEY));
        final var selected = knowledge.loadPin(required(spec, BestieWorkerSessionFactory.KNOWLEDGE_PIN_KEY));
        require(selected.project().equals(spec.task().project()), "canonical project changed");
        final var policy = mapper.fromString(KnowledgePolicy.class, required(spec, POLICY_PIN_KEY));
        final var access = adapter.bind(
                selected, Path.of(pin.workspace()), "bestie-admitted", "invocation", policy, null, spec.taskId());
        return new BestieWorkerSessionFactory(
                sessions, client, configuration, providers, scratch, tools, mapper, access, qualification, credentials);
    }

    @Override
    public WorkerProtocol.Completion execute(
            final RunSpec spec, final Map<String, String> checkpoints, final WorkerControl control) {
        require(executed.compareAndSet(false, true), "fresh worker process required");
        final BestieWorkerSessionFactory factory;
        try {
            require(!control.cancelled(), "revoked worker");
            factory = sessionFactory(spec);
        } catch (final RuntimeException failure) {
            control.startupFailedBeforeTask(failure);
            throw failure;
        }
        return new BestieTaskWorkerRuntime((run, authority) -> factory.openTask(run, authority, taskSessions), mapper)
                .execute(spec, checkpoints, control);
    }

    /** Exact argv for WorkerLauncher: no shell, no credentials, no ambient environment dependency. */
    public static List<String> jvmCommand(final Path java, final String classpath) {
        require(java.isAbsolute(), "absolute Java executable required");
        require(classpath != null && !classpath.isBlank(), "worker classpath required");
        return List.of(
                java.toString(),
                "-Djdk.httpclient.disableRetryConnect=true",
                "-Djdk.httpclient.enableAllMethodRetry=false",
                "-cp",
                classpath,
                "io.yupiik.fusion.framework.api.main.CliLauncher",
                "bestie",
                "worker",
                "--interactive",
                "false");
    }

    private static String required(final RunSpec spec, final String key) {
        final var value = spec.pins().get(key);
        require(value != null && !value.isBlank() && value.length() <= 512 * 1024, "missing/oversized worker pin");
        return value;
    }

    private static void require(final boolean condition, final String reason) {
        if (!condition) {
            throw new IllegalArgumentException("unsupported-capability: " + reason);
        }
    }
}
