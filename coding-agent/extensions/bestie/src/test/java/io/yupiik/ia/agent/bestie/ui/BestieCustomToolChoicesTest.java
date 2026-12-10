/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieToolsCommand;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.tools.custom.CustomToolExecutor;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class BestieCustomToolChoicesTest {
    @Test
    void cliPrintsOnlyThePolicyFilteredObservation(final JsonMapper mapper) {
        final var port = new BestieCustomToolChoices(
                catalog(mapper),
                () -> false,
                (owner, policy) -> "reviewed".equals(policy) ? Set.of("_query-tool") : Set.of());
        final var management = new BestieManagement(Map.of(BestieCustomToolChoices.PAGE, port));
        final var output = new ByteArrayOutputStream();
        try (final var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            new BestieToolsCommand(
                            new BestieToolsCommand.Conf("reviewed"),
                            management,
                            new BestieManagement.Owner("owner"),
                            new Stdout(stream),
                            mapper)
                    .run();
        }
        final var wire = mapper.fromString(Map.class, output.toString(StandardCharsets.UTF_8));
        assertEquals("disabled", wire.get("status"));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("custom:_query-tool"));
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("/private/"));
    }

    @Test
    void filtersByOwnerPolicyAndProjectsOnlySafeMetadataWithoutExecution(final JsonMapper mapper) {
        final var port = new BestieCustomToolChoices(
                catalog(mapper),
                () -> true,
                (owner, policy) ->
                        owner.id().equals("owner") && policy.equals("reviewed") ? Set.of("_query-tool") : Set.of());
        final var management = new BestieManagement(Map.of(BestieCustomToolChoices.PAGE, port));
        final var owner = new BestieManagement.Owner("owner");
        final var view = management
                .read(owner, BestieCustomToolChoices.PAGE, "reviewed")
                .toCompletableFuture()
                .join();
        assertEquals("available", view.status());
        assertEquals(
                List.of("_query-tool"),
                view.rows().stream().map(BestieManagement.Row::id).toList());
        final var fields = view.rows().getFirst().fields();
        assertEquals(Set.of("name", "description", "readonly", "enabled", "trust"), fields.keySet());
        assertEquals("custom:_query-tool", fields.get("trust"));
        assertEquals(true, fields.get("readonly"));
        assertEquals(true, fields.get("enabled"));
        assertTrue(view.actions().isEmpty());
        assertTrue(view.rows().getFirst().actions().isEmpty());
        final var json = mapper.toString(view.json());
        for (final var privateValue : List.of("/private/", "secret-argument", "TOKEN", "private-value", "jsonSchema")) {
            assertFalse(json.contains(privateValue));
        }
        for (final var policy : List.of("", "unknown")) {
            assertTrue(management
                    .read(owner, BestieCustomToolChoices.PAGE, policy)
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
        }
        assertTrue(management
                .read(new BestieManagement.Owner("other"), BestieCustomToolChoices.PAGE, "reviewed")
                .toCompletableFuture()
                .join()
                .rows()
                .isEmpty());
        assertTrue(BestieManagement.allowed(BestieCustomToolChoices.PAGE).isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieManagement.Command(
                        BestieCustomToolChoices.PAGE,
                        BestieManagement.Action.SAVE,
                        "",
                        "rev",
                        "rev",
                        "request",
                        true,
                        Map.of()));
        assertThrows(SecurityException.class, () -> port.mutate(owner, null));
    }

    @Test
    void reobservesEnablementAndPolicyWithoutTurningMetadataIntoGrants(final JsonMapper mapper) {
        final var enabled = new AtomicBoolean(false);
        final var allow = new AtomicBoolean(true);
        final var port = new BestieCustomToolChoices(
                catalog(mapper), enabled::get, (owner, policy) -> allow.get() ? Set.of("_query-tool") : Set.of());
        final var owner = new BestieManagement.Owner("owner");
        final var disabled = port.read(owner, "reviewed").toCompletableFuture().join();
        assertEquals("disabled", disabled.status());
        assertEquals(false, disabled.rows().getFirst().fields().get("enabled"));
        enabled.set(true);
        assertEquals(
                true,
                port.read(owner, "reviewed")
                        .toCompletableFuture()
                        .join()
                        .rows()
                        .getFirst()
                        .fields()
                        .get("enabled"));
        allow.set(false);
        assertTrue(
                port.read(owner, "reviewed").toCompletableFuture().join().rows().isEmpty());
    }

    private static CustomToolCatalog catalog(final JsonMapper mapper) {
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                {"tools":{"custom":[
                  {"name":"_query-tool","description":"Search metadata","readonly":true,
                   "enabled":true,"timeoutSeconds":60,"maxInputBytes":1024,"maxOutputBytes":1024,
                   "jsonSchema":"{\\\"type\\\":\\\"object\\\"}","binary":"/private/binary",
                   "args":["secret-argument"],"directory":"/private/directory",
                   "environment":{"set":{"TOKEN":"private-value"}}},
                  {"name":"hidden","description":"Not permitted","jsonSchema":"{\\\"type\\\":\\\"object\\\"}",
                   "enabled":true,"timeoutSeconds":60,"maxInputBytes":1024,"maxOutputBytes":1024,
                   "binary":"/private/other"}
                ]}}
                """);
        return new CustomToolCatalog(configuration, mapper, new CustomToolExecutor() {
            @Override
            public ToolResult execute(
                    final CustomToolConfiguration config, final Map<String, Object> args, final ToolContext context) {
                throw new AssertionError("Discovery must never execute tools");
            }
        });
    }
}
