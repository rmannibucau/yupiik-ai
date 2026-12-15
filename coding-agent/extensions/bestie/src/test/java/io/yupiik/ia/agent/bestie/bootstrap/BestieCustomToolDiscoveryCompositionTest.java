/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.ui.BestieCustomToolChoices;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCustomToolDiscoveryCompositionTest {
    @Test
    void registeredPortReadsLiveTrustedPolicyAndEnablementWithoutExecution(@TempDir final Path root) throws Exception {
        final var home = root.resolve("bestie");
        Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var base = root.resolve("configuration.json");
        final var document = """
                {"tools":{"custom":[
                  {"name":"_query-tool","description":"Safe metadata","readonly":true,
                   "jsonSchema":"{\\"type\\":\\"object\\"}","binary":"/private/never-execute"},
                  {"name":"hidden","description":"Not permitted",
                   "jsonSchema":"{\\"type\\":\\"object\\"}","binary":"/private/never-execute-either"}]},
                 "bestie":{"learning":{"enabled":false,"publication":"off"},
                   "customTools":{"enabled":false},
                   "executionPolicies":{"reviewed":{"tools":["_query-tool","not-in-catalog"]}}}}
                """;
        Files.writeString(base, document);
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var args = List.of(
                "bestie",
                "tools",
                "--storageHome",
                root.toString(),
                "--bestie-execution-tempRoot",
                root.resolve("scratch").toString());
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .start();
                final var identity = container.lookup(BestieManagement.Owner.class);
                final var management = container.lookup(BestieManagement.class)) {
            final var owner = identity.instance();
            final var service = management.instance();
            final var disabled = read(service, owner, "reviewed");
            assertEquals("disabled", disabled.status());
            assertEquals(
                    List.of("_query-tool"),
                    disabled.rows().stream().map(BestieManagement.Row::id).toList());
            assertEquals(false, disabled.rows().getFirst().fields().get("enabled"));
            assertEquals(
                    "custom:_query-tool", disabled.rows().getFirst().fields().get("trust"));
            assertFalse(disabled.json().toString().contains("/private/"));
            assertTrue(read(service, new BestieManagement.Owner("other-owner"), "reviewed")
                    .rows()
                    .isEmpty());
            for (final var policy : List.of("", "unknown", "REVIEWED")) {
                assertTrue(read(service, owner, policy).rows().isEmpty(), policy);
            }
            assertThrows(IllegalArgumentException.class, () -> read(service, owner, " reviewed"));

            Files.writeString(base, document.replace("\"enabled\":false", "\"enabled\":true"));
            final var enabled = read(service, owner, "reviewed");
            assertEquals("available", enabled.status());
            assertEquals(true, enabled.rows().getFirst().fields().get("enabled"));

            Files.writeString(base, document.replace("\"_query-tool\",\"not-in-catalog\"", "\"hidden\""));
            assertEquals(
                    List.of("hidden"),
                    read(service, owner, "reviewed").rows().stream()
                            .map(BestieManagement.Row::id)
                            .toList());
            for (final var tools : List.of("[]", "{}")) {
                Files.writeString(base, document.replace("[\"_query-tool\",\"not-in-catalog\"]", tools));
                assertTrue(read(service, owner, "reviewed").rows().isEmpty(), tools);
            }
            for (final var tools : List.of("null", "[null]")) {
                Files.writeString(base, document.replace("[\"_query-tool\",\"not-in-catalog\"]", tools));
                assertThrows(IllegalArgumentException.class, () -> read(service, owner, "reviewed"));
            }
            Files.writeString(base, document.replace("\"reviewed\":", "\"removed\":"));
            assertTrue(read(service, owner, "reviewed").rows().isEmpty());
            assertFalse(Files.exists(home.resolve("sessions")));
            assertFalse(Files.exists(home.resolve("control")));
        }
    }

    private BestieManagement.View read(
            final BestieManagement management, final BestieManagement.Owner owner, final String policy) {
        return management
                .read(owner, BestieCustomToolChoices.PAGE, policy)
                .toCompletableFuture()
                .join();
    }
}
