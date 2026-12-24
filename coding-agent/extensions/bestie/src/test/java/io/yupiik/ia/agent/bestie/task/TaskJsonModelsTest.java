/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.core.event.EventSender;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class TaskJsonModelsTest {
    @Test
    void generatedRecordCodecsPreserveLongsTypedDefinitionsAndImmutableNestedValues() {
        final var codecs = new FusionModule() {
            @Override
            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                return (runtime, bean) ->
                        bean.type().getTypeName().startsWith("io.yupiik.fusion.json.serialization.JsonCodec<")
                                        && bean.type().getTypeName().contains("io.yupiik.ia.agent.bestie.")
                                || bean.type() == JsonMapper.class
                                || bean.type() == Configuration.class
                                || bean.type() == RuntimeContainer.class
                                || bean.type() == EventSender.class
                                || bean instanceof ProvidedInstanceBean<?>;
            }

            @Override
            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                return (runtime, listener) -> false;
            }
        };
        try (final var container = ConfiguringContainer.of().register(codecs).start();
                final var handle = container.lookup(JsonMapper.class)) {
            final var mapper = handle.instance();
            final var omitted = mapper.fromString(TaskDefinition.class, "{}");
            assertNull(omitted.independentRuns());
            assertFalse(omitted.withDefaultLimits().permitsIndependentRuns());
            assertFalse(mapper.toString(omitted).contains("independentRuns"));
            for (final var value : List.of(true, false)) {
                final var definition = mapper.fromString(TaskDefinition.class, "{\"independentRuns\":" + value + "}");
                assertEquals(value, definition.permitsIndependentRuns());
                assertEquals(
                        value,
                        mapper.fromString(TaskDefinition.class, mapper.toString(definition))
                                .independentRuns());
            }
            assertEquals(
                    TaskDefinition.UnconfirmedEffects.ALLOW_NEXT_RUN,
                    mapper.fromString(TaskDefinition.class, "{}")
                            .withDefaultLimits()
                            .recovery()
                            .onUnconfirmedEffects());
            Map.of(
                            "allow-next-run",
                            TaskDefinition.UnconfirmedEffects.ALLOW_NEXT_RUN,
                            "require-reconciliation",
                            TaskDefinition.UnconfirmedEffects.REQUIRE_RECONCILIATION)
                    .forEach((value, policy) -> {
                        final var json = "{\"onUnconfirmedEffects\":\"" + value + "\"}";
                        final var recovery = mapper.fromString(TaskDefinition.Recovery.class, json);
                        assertEquals(policy, recovery.onUnconfirmedEffects());
                        assertEquals(json, mapper.toString(recovery));
                    });
            assertThrows(
                    IllegalArgumentException.class,
                    () -> mapper.fromString(TaskDefinition.Recovery.class, "{\"onUnconfirmedEffects\":\"typo\"}"));
            final var value = mapper.fromString(
                    TaskDefinition.Value.class, "{\"type\":\"integer\",\"integerValue\":9223372036854775807}");
            assertEquals(Long.MAX_VALUE, value.integerValue());
            assertEquals(value, mapper.fromString(TaskDefinition.Value.class, mapper.toString(value)));
            final var task = mapper.fromString(TaskDefinition.class, """
                {"name":"Audit","agent":"auditor","skills":["review"],"project":"project",
                 "prompt":"Inspect the authorized scope","executionPolicy":"audit","mode":"BUILD",
                 "modelRef":"$local/main","compactionModelRef":"$local/small",
                 "knowledge":{"scopes":[],"references":[{"kind":"skill","id":"review","required":false}],
                              "providerExceptions":[{"sourceId":"source","policyId":"policy","policyRevision":"revision","allowedModelRefs":["model"]}]},
                 "limits":{"maxDuration":"PT1H","maxRequests":12,"maxInputTokens":96000,"maxOutputTokens":12000,
                           "maxToolCalls":80,"maxResultBytes":1048576,"maxArtifactBytes":16777216},
                 "reports":{"enabled":true,"required":true,"maxReportBytes":5242880,"retention":"P3D"}}
                """);
            assertEquals(task, mapper.fromString(TaskDefinition.class, mapper.toString(task)));
            assertEquals(new TaskDefinition.Reports(true, true, 5242880L, "P3D"), task.reports());
            assertFalse(mapper.toString(task.reports()).contains("stylesheets"));
            assertEquals("$local/small", task.withDefaultLimits().compactionModelRef());
            assertNull(mapper.fromString(TaskDefinition.class, "{}").compactionModelRef());
            final var optOut = mapper.fromString(TaskDefinition.class, "{\"compactionModelRef\":\"\"}");
            assertEquals(
                    "",
                    mapper.fromString(TaskDefinition.class, mapper.toString(optOut))
                            .compactionModelRef());
            // JSON decoding must not change the identity or deadline of an already pinned run.
            assertNull(task.limits().maxInvocationDuration());
            assertEquals("PT15M", task.withDefaultLimits().limits().maxInvocationDuration());
            assertTrue(task.knowledge().scopes().isEmpty());
            assertFalse(task.knowledge().references().getFirst().required());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> task.knowledge()
                            .providerExceptions()
                            .getFirst()
                            .allowedModelRefs()
                            .clear());
            final var restrictions = mapper.fromString(
                    TaskDefinition.Restrictions.class,
                    "{\"tools\":[],\"filesystem\":{\"allowRead\":[\"${projectdir}\"],\"allowWrite\":[]},\"network\":{\"allowedDomains\":[]}}");
            assertTrue(restrictions.tools().isEmpty());
            assertNull(restrictions.integrations());
            assertNull(restrictions.filesystem().denyRead());
            assertTrue(restrictions.filesystem().allowWrite().isEmpty());
            assertTrue(restrictions.network().allowedDomains().isEmpty());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> restrictions.filesystem().allowRead().clear());
            assertEquals(
                    restrictions, mapper.fromString(TaskDefinition.Restrictions.class, mapper.toString(restrictions)));
            final var automation = mapper.fromString(AutomationDefinition.class, """
                {"enabled":false,"trigger":{"type":"cron","expression":"30 8 * * 1-5","timezone":"Europe/Paris"},
                 "action":{"type":"agent-task","task":"audit","inputs":{"limit":{"type":"integer","integerValue":12}}}}
                """);
            assertEquals(automation, mapper.fromString(AutomationDefinition.class, mapper.toString(automation)));
            assertEquals(12L, automation.action().inputs().get("limit").integerValue());
            assertNull(automation.action().compactionModelRef());
            final var inline = mapper.fromString(AutomationDefinition.Action.class, """
                {"type":"agent-task","compactionModelRef":"$local/small",
                 "reports":{"enabled":true,"stylesheets":{
                   "https://cdn.example.com/Report.css":{"css":"p{color:red}","auto":true},
                   "https://cdn.example.com/other.css":{"css":"p{color:blue}"}
                 }}}
                """);
            assertEquals("$local/small", inline.compactionModelRef());
            assertEquals(
                    Map.of(
                            "https://cdn.example.com/Report.css",
                                    new TaskDefinition.Reports.Stylesheet("p{color:red}", true),
                            "https://cdn.example.com/other.css",
                                    new TaskDefinition.Reports.Stylesheet("p{color:blue}", null)),
                    inline.reports().stylesheets());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> inline.reports().stylesheets().clear());
            assertEquals(inline, mapper.fromString(AutomationDefinition.Action.class, mapper.toString(inline)));
            final var outcome = mapper.fromString(TaskOutcome.class, """
                {"status":"waiting","summary":"Await feedback","artifacts":["evidence"],
                 "evidence":[{"reference":"evidence","qualification":"agent-reported"}],
                 "checkpoint":"checkpoint","reason":"Wait","nextEvaluation":"2026-11-26T10:05:00Z"}
                """);
            assertEquals(outcome, mapper.fromString(TaskOutcome.class, mapper.toString(outcome)));
        }
    }
}
