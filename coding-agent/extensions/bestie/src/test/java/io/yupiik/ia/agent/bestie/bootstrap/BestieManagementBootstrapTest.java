/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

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
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementBootstrapTest {
    @Test
    void privateHomeOwnerAndSharedInspectionResolveWithoutRuntimeOrOptionalReportAdapters(@TempDir final Path root)
            throws Exception {
        final var home = root.resolve("bestie");
        Files.createDirectory(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(root.resolve("configuration.json"), """
            {"provider":{"providers":[{"id":"configured","baseUrl":"http://127.0.0.1:1/v1",
               "apiKey":"not-a-real-credential","model":"model"}]},
             "tools":{"custom":[{"name":"mail_read","description":"Read owner mail","readonly":true,
               "jsonSchema":"{\\"type\\":\\"object\\"}","binary":"/private/mail-reader"},
               {"name":"private_admin","description":"Not permitted","jsonSchema":"{\\"type\\":\\"object\\"}",
                "binary":"/private/admin"}]},
             "bestie":{"learning":{"enabled":false,"publication":"off"},
               "executionPolicies":{"mail-policy":{"tools":["mail_read"]}},
               "dataPolicies":{"private":{"allowedModelRefs":["$configured/model"]}}}}
            """);
        Files.writeString(home.resolve("configuration.json"), "{}");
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
                        .start();
                final var identity = container.lookup(BestieManagement.Owner.class);
                final var management = container.lookup(BestieManagement.class)) {
            final var owner = identity.instance();
            assertEquals("local-owner", owner.id());
            final var tools = management
                    .instance()
                    .read(owner, BestieCustomToolChoices.PAGE, "mail-policy")
                    .toCompletableFuture()
                    .join();
            assertEquals("disabled", tools.status());
            assertEquals(
                    List.of("mail_read"),
                    tools.rows().stream().map(BestieManagement.Row::id).toList());
            assertEquals("custom:mail_read", tools.rows().getFirst().fields().get("trust"));
            assertFalse(tools.json().toString().contains("/private/"));
            assertTrue(management
                    .instance()
                    .read(owner, BestieCustomToolChoices.PAGE, "unknown")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            assertTrue(management
                    .instance()
                    .read(new BestieManagement.Owner("forged-owner"), BestieCustomToolChoices.PAGE, "mail-policy")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            assertThrows(
                    SecurityException.class,
                    () -> management.instance().read(new BestieManagement.Owner("forged-report-owner"), "reports", ""));
            for (final var page : List.of(
                    "tasks", "automations", "settings", "inbox", "activity", "diagnostics", "reports", "knowledge")) {
                final var view = management
                        .instance()
                        .read(owner, page, "")
                        .toCompletableFuture()
                        .get();
                assertNotEquals("unavailable", view.status(), page);
                assertEquals(
                        List.of("tasks", "automations", "settings").contains(page),
                        view.actions().contains(BestieManagement.Action.SAVE),
                        page);
            }
            final var canonical = management
                    .instance()
                    .read(owner, "knowledge", "")
                    .toCompletableFuture()
                    .join();
            assertTrue(canonical.actions().contains(BestieManagement.Action.REMEMBER));
            final var secret = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REMEMBER,
                    "",
                    canonical.revision(),
                    canonical.revision(),
                    "reject-configured-secret",
                    true,
                    Map.of(
                            "text",
                            "Store not-a-real-credential for later.",
                            "scope",
                            "global",
                            "dataPolicy",
                            "private",
                            "modelRef",
                            "$configured/model"));
            assertEquals(
                    "denied",
                    management
                            .instance()
                            .mutate(owner, secret)
                            .toCompletableFuture()
                            .join()
                            .status());
            assertEquals(
                    canonical.revision(),
                    management
                            .instance()
                            .read(owner, "knowledge", "")
                            .toCompletableFuture()
                            .join()
                            .revision());
            final var remember = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.REMEMBER,
                    "",
                    canonical.revision(),
                    canonical.revision(),
                    "current-owner-remember",
                    true,
                    Map.of(
                            "text",
                            "Prefer focused production-wiring regressions.",
                            "scope",
                            "global",
                            "dataPolicy",
                            "private",
                            "modelRef",
                            "$configured/model"));
            final var remembered = management
                    .instance()
                    .mutate(owner, remember)
                    .toCompletableFuture()
                    .join();
            assertEquals("saved", remembered.status(), remembered.message());
            assertEquals(
                    remembered,
                    management
                            .instance()
                            .mutate(owner, remember)
                            .toCompletableFuture()
                            .join());
            final var detail = management
                    .instance()
                    .read(owner, "knowledge", (String) remembered.data().get("itemId"))
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .getFirst();
            assertEquals(
                    "Prefer focused production-wiring regressions.",
                    detail.fields().get("body"));
            assertEquals(true, detail.fields().get("humanProtected"));
            assertEquals(List.of(BestieManagement.Action.FORGET), detail.actions());
            final var forget = new BestieManagement.Command(
                    "knowledge",
                    BestieManagement.Action.FORGET,
                    detail.id(),
                    detail.revision(),
                    detail.revision(),
                    "current-owner-forget",
                    true,
                    Map.of());
            final var forgotten = management
                    .instance()
                    .mutate(owner, forget)
                    .toCompletableFuture()
                    .join();
            assertEquals("forgotten", forgotten.status(), forgotten.message());
            assertEquals(
                    forgotten,
                    management
                            .instance()
                            .mutate(owner, forget)
                            .toCompletableFuture()
                            .join());
            final var afterForget = management
                    .instance()
                    .read(owner, "knowledge", detail.id())
                    .toCompletableFuture()
                    .join();
            assertTrue(afterForget.rows().isEmpty()
                    || !afterForget.rows().getFirst().fields().containsKey("body"));
            final var settings = management
                    .instance()
                    .read(owner, "settings", "")
                    .toCompletableFuture()
                    .join();
            final var save = new BestieManagement.Command(
                    "settings",
                    BestieManagement.Action.SAVE,
                    "settings",
                    settings.revision(),
                    settings.revision(),
                    "owner-save-retention",
                    true,
                    Map.of("overlay", Map.of("bestie", Map.of("retention", Map.of("maxAge", "P3D")))));
            management.instance().mutate(owner, save).toCompletableFuture().join();
            management.instance().mutate(owner, save).toCompletableFuture().join();
            assertTrue(Files.readString(home.resolve("configuration.json")).contains("P3D"));
            assertFalse(Files.exists(home.resolve("sessions")));
            assertFalse(Files.exists(home.resolve("control")));
        }
        final var profile = new BestieProductProfile(
                root, root.resolve("configuration.json"), home, home.resolve("configuration.json"));
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(IllegalStateException.class, () -> new BestieDomainProducer().managementOwner(profile));
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        assertEquals(
                "local-owner",
                new BestieDomainProducer().managementOwner(profile).id());
    }
}
