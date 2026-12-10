/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskChildSessionsTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"revision", "policy"})
    void changedRegistrationFencesAppendAndNestedDelegation(final String mutation) throws Exception {
        try (final var container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) ->
                                bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == Emitter.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start()) {
            final var mapper = container.lookup(JsonMapper.class).instance();
            final var directory = temporary.toRealPath();
            final var configuration = mapper.fromString(
                    CodingAgentConfiguration.class,
                    "{\"storageHome\":\"" + directory + "\",\"workingDir\":\"" + directory
                            + "\",\"memory\":{\"mode\":\"AUTO\"},\"skills\":{\"enabled\":false}}");
            final var clock = Clock.systemUTC();
            final var journal = new BestieJournal(directory.resolve("state/journal"));
            final var records = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            final var gate = new ServiceAdmissionGate(directory, journal, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            final var adapter = new BestieKnowledgeAdapter(
                    configuration, knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "task-pin",
                    directory.toString(),
                    "",
                    destination,
                    Set.of(),
                    24000,
                    clock.instant());
            final var bound = adapter.bind(pin, directory, "admitted", "invocation", policy, null);
            final var task = mapper.fromString(
                    TaskDefinition.class, "{\"project\":\"" + directory + "\",\"modelRef\":\"$p/m\"}");
            final var spec = new RunSpec(
                    "task",
                    "1",
                    "1",
                    task,
                    Map.of(),
                    Map.of(),
                    List.of(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    "");
            final var sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    mapper,
                    clock,
                    (run, route) -> new LearningSources.Setup("tasks", "1", policy, true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()));
            Files.writeString(
                    directory.resolve("configuration.json"), "{\"bestie\":{\"learning\":{\"enabled\":true}}}");
            final var childProfile = new BestieProductProfile(
                    directory.resolve("ordinary"),
                    directory.resolve("ordinary/configuration.json"),
                    directory,
                    directory.resolve("configuration.json"));
            final var children = new BestieChildSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    mapper,
                    clock,
                    new BestieConfigurationService(
                            childProfile,
                            mapper,
                            new BestieRuntimeConfiguration(
                                    configuration.storageHome(), configuration.memory(), configuration.skills())),
                    childProfile);
            final var settings = new ChatSettings("p", "m", null, null);
            try (final var root = sessions.open(spec, bound, settings, () -> true)) {
                final var child = root.child("runtime-child", "turn", "untrusted-policy");
                try (final var history = children.open(new SubagentSessionHook.Origin(
                        root.id(),
                        "runtime-child",
                        "turn",
                        directory,
                        settings,
                        CanonicalKnowledgeAccess.Selection.canonicalRequired(child)))) {
                    history.append(SessionEntry.of(1, "user", "first", null, null, null));
                    history.append(SessionEntry.of(2, "assistant", "second", null, null, null));
                    child.checkActive(); // Evidence boundary updates alone do not change authority.
                    final var source = sources.all().stream()
                            .filter(value -> value.purpose() == LearningSources.Purpose.SUBAGENT)
                            .findFirst()
                            .orElseThrow();
                    final var changedPolicy = "policy".equals(mutation)
                            ? new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                                    "additional", "1", List.of(destination), true, true, Long.MAX_VALUE)))
                            : source.policy();
                    sources.eligibility(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            source.id(),
                            true,
                            "revision".equals(mutation) ? "2" : source.authorizationRevision(),
                            changedPolicy);
                    assertTrue(knowledge.permits(
                            sources.get(source.id()).policy(),
                            destination,
                            KnowledgePolicy.Use.REUSE,
                            clock.instant()));
                    assertThrows(IllegalArgumentException.class, child::checkActive);
                    assertThrows(IllegalArgumentException.class, () -> child.child("grandchild", "turn", "ignored"));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> history.append(SessionEntry.of(3, "user", "late", null, null, null)));
                    assertEquals(
                            List.of("first", "second"),
                            store.load(source.session()).stream()
                                    .map(value -> value.content())
                                    .toList());
                }
            }
        }
    }
}
