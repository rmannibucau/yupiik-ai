/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieInboxIntegrationTest {
    @TempDir
    Path home;

    @Test
    void separateCliListsSharedInboxWithoutAcknowledging() throws Exception {
        configure();
        try (final var container = container();
                final var mapper = container.lookup(JsonMapper.class);
                final var inbox = container.lookup(InboxService.class);
                final var journal = container.lookup(BestieJournal.class)) {
            final var before = Instant.now().plus(Duration.ofDays(2)).toEpochMilli();
            inbox.instance().put("put", 0, "item", 0, content("Needs reconciliation"), null);
            final var item = inbox.instance().get("owner", "item");
            assertTrue(item.expiresAt() >= before);
            assertTrue(
                    item.expiresAt() <= Instant.now().plus(Duration.ofDays(2)).toEpochMilli());
            assertEquals(1, journal.instance().snapshot().revision());

            final var listed = cli(mapper.instance(), "inbox", "list", "--owner-id", "owner", "--unread-only", "true");
            assertEquals(1, ((Number) listed.get("journalRevision")).longValue());
            assertEquals(1, ((List<?>) listed.get("items")).size());
            assertTrue(inbox.instance().get("owner", "item").unread(), "Listing must not acknowledge");
            assertEquals(1, journal.instance().snapshot().revision());
        }
        noExecution();
    }

    @Test
    void separateCliAcknowledgmentReplayRetainsReceiptAndAttention() throws Exception {
        configure();
        try (final var container = container();
                final var mapper = container.lookup(JsonMapper.class);
                final var inbox = container.lookup(InboxService.class);
                final var journal = container.lookup(BestieJournal.class)) {
            inbox.instance().put("put", 0, "item", 0, content("Needs reconciliation"), null);
            final var acknowledgment = cli(
                    mapper.instance(),
                    "inbox",
                    "acknowledge",
                    "--owner-id",
                    "owner",
                    "--id",
                    "item",
                    "--revision",
                    "1",
                    "--expected-journal-revision",
                    "1",
                    "--transaction-id",
                    "ack");
            assertEquals(2, ((Number) acknowledgment.get("journalRevision")).longValue());
            assertEquals(
                    acknowledgment,
                    cli(
                            mapper.instance(),
                            "inbox",
                            "acknowledge",
                            "--owner-id",
                            "owner",
                            "--id",
                            "item",
                            "--revision",
                            "1",
                            "--expected-journal-revision",
                            "1",
                            "--transaction-id",
                            "ack"));
            assertFalse(inbox.instance().get("owner", "item").unread());
            assertTrue(inbox.instance().get("owner", "item").content().needsAttention());
            assertEquals(2, journal.instance().snapshot().revision());
        }
        noExecution();
    }

    @Test
    void separateCliUnreadListingExcludesAcknowledgedItemsWithoutRewritingHistory() throws Exception {
        configure();
        try (final var container = container();
                final var mapper = container.lookup(JsonMapper.class);
                final var inbox = container.lookup(InboxService.class);
                final var journal = container.lookup(BestieJournal.class)) {
            inbox.instance().put("put", 0, "item", 0, content("Needs reconciliation"), null);
            inbox.instance().acknowledge("ack", 1, "owner", "item", 1);
            assertTrue(
                    ((List<?>) cli(mapper.instance(), "inbox", "list", "--owner-id", "owner", "--unread-only", "true")
                                    .get("items"))
                            .isEmpty());
            assertEquals(2, journal.instance().snapshot().revision());
            assertTrue(inbox.instance().get("owner", "item").content().needsAttention());
        }
        noExecution();
    }

    @Test
    void separateCliReconcilesDeliveryWithoutExecutionReplayOrAcknowledgment() throws Exception {
        configure();
        try (final var container = container();
                final var mapper = container.lookup(JsonMapper.class);
                final var journal = container.lookup(BestieJournal.class);
                final var inbox = container.lookup(InboxService.class)) {
            journal.instance().commit("finished", 0, "coordinator", "state", """
                {"runs":{"run":{"id":"run","spec":{"taskId":"task","inputs":{},"pins":{},"claims":[],
                  "budget":{"expiresAt":"2099-01-01T00:00:00Z"}},"status":"succeeded",
                  "outcome":{"status":"completed","summary":"Ready","artifacts":[],"evidence":[]},
                  "checkpoints":{}}},"schedules":{},"receipts":{}}
                """.getBytes(StandardCharsets.UTF_8));
            final var delivered = cli(mapper.instance(), "inbox", "deliver", "--run-id", "run");
            assertEquals("DELIVERED", delivered.get("status"));
            assertEquals(1, ((Number) delivered.get("contentRevision")).longValue());
            final var id = (String) delivered.get("inboxId");
            assertTrue(inbox.instance().get("owner", id).unread());
            assertEquals(
                    "succeeded", inbox.instance().get("owner", id).content().outcome());
            assertEquals(2, journal.instance().snapshot().revision());

            assertEquals(
                    "UNCHANGED",
                    cli(mapper.instance(), "inbox", "deliver", "--run-id", "run")
                            .get("status"));
            assertEquals(2, journal.instance().snapshot().revision(), "Delivery replay must create no new receipt");
            assertTrue(inbox.instance().get("owner", id).unread());
        }
        noExecution();
        assertFalse(Files.exists(home.resolve("sessions")));
    }

    @Test
    void separateCliMissingDeliveryLeavesExistingInboxAndJournalUnchanged() throws Exception {
        configure();
        try (final var container = container();
                final var mapper = container.lookup(JsonMapper.class);
                final var inbox = container.lookup(InboxService.class);
                final var journal = container.lookup(BestieJournal.class)) {
            inbox.instance().put("put", 0, "item", 0, content("Needs reconciliation"), null);
            final var before = inbox.instance().get("owner", "item");
            assertEquals(
                    "NOT_FOUND",
                    cli(mapper.instance(), "inbox", "deliver", "--run-id", "missing")
                            .get("status"));
            assertEquals(1, journal.instance().snapshot().revision());
            assertEquals(before, inbox.instance().get("owner", "item"));
        }
        noExecution();
        assertFalse(Files.exists(home.resolve("sessions")));
    }

    @Test
    void runtimeInventoryRejectsSecretsBeforeCommitAndBeforeLaterDisclosure() throws Exception {
        configure();
        try (final var container = container();
                final var inbox = container.lookup(InboxService.class);
                final var registry = container.lookup(SecretRegistry.class);
                final var journal = container.lookup(BestieJournal.class)) {
            registry.instance().registerValues("known-credential-12345");
            final var rejected = assertThrows(
                    BestieJournal.JournalException.class,
                    () -> inbox.instance().put("secret", 0, "item", 0, content("Found known-credential-12345"), null));
            assertEquals("secret-bearing-content", rejected.code());
            assertEquals(0, journal.instance().snapshot().revision());
            inbox.instance().put("put", 0, "item", 0, content("later-credential-67890"), null);
            assertEquals(1, inbox.instance().list("owner", false, false).size());
            registry.instance().registerValues("later-credential-67890");
            assertThrows(
                    BestieJournal.JournalException.class, () -> inbox.instance().list("owner", false, false));
            assertEquals(1, journal.instance().snapshot().revision(), "Disclosure check must not rewrite history");
        }
        noExecution();
    }

    private InboxService.Content content(final String summary) {
        return new InboxService.Content("run", summary, "reconciliation-required", true, List.of(), List.of());
    }

    private void configure() throws Exception {
        Files.writeString(home.resolve("configuration.json"), """
            {"bestie":{"retention":{"maxAge":"P3D","inbox":{"maxAge":"P2D"}}}}
            """);
    }

    private RuntimeContainer container() {
        final var args = arguments("inbox", "list", "--owner-id", "owner");
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .start();
    }

    private List<String> arguments(final String... command) {
        final var args = new ArrayList<>(List.of("bestie"));
        args.addAll(List.of(command));
        args.addAll(List.of(
                "--storageHome",
                home.toString(),
                "--bestie-execution-tempRoot",
                home.resolve("scratch").toString()));
        return args;
    }

    private Map<String, Object> cli(final JsonMapper mapper, final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), "io.yupiik.fusion.framework.api.main.CliLauncher"));
        command.addAll(arguments(arguments));
        final var output = home.resolve("cli.json");
        final var error = home.resolve("cli-error.txt");
        final var process = new ProcessBuilder(command)
                .redirectOutput(output.toFile())
                .redirectError(error.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Model-free CLI did not terminate");
            assertEquals(0, process.exitValue(), Files.readString(error));
            return BestieConfigurationDocument.parse(mapper, Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "CLI termination not confirmed");
            }
        }
    }

    private void noExecution() {
        assertFalse(Files.exists(home.resolve("bestie/sessions")));
        assertFalse(Files.exists(home.resolve("bestie/configuration.json")));
        assertFalse(Files.exists(home.resolve("bestie/state/coordinator")));
    }
}
