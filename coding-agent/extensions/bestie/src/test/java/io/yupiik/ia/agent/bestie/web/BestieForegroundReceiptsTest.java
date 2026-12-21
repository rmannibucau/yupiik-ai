/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieForegroundReceiptsTest {
    @TempDir
    Path home;

    private ArtifactTestSupport support;
    private JsonMapper mapper;

    @BeforeEach
    void setUp() {
        support = new ArtifactTestSupport(home);
        mapper = support.mapper();
    }

    @AfterEach
    void tearDown() {
        support.close();
    }

    private BestieForegroundCommand.Conf input() {
        return new BestieForegroundCommand.Conf(
                "human prompt", true, null, "project", "/work", "provider", "model", null, null);
    }

    private BestieForegroundReceipts.Result complete(final String id) {
        return new BestieForegroundReceipts.Result(id, "complete", "owned-session", List.of("assistant answer"));
    }

    @Test
    void durableReceiptSurvivesRestartCheckpointAndLostResponse() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var receipts = new BestieForegroundReceipts(journal, mapper);
        final var calls = new AtomicInteger();
        assertEquals("absent", receipts.inspect("request", input()).status());
        assertEquals(0, journal.snapshot().revision());
        final var result = receipts.execute("request", input(), () -> {
            calls.incrementAndGet();
            assertEquals(1, journal.snapshot().revision(), "Fence must be durable before any backend work");
            return complete("request");
        });
        journal.checkpoint();
        final var reopened = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        assertEquals(result, reopened.execute("request", input(), () -> fail("Lost response must not replay")));
        assertEquals(result, reopened.inspect("request", input()));
        assertEquals(1, calls.get());
        assertEquals(2, journal.snapshot().revision());
        assertTrue(journal.snapshot().entries().stream()
                .allMatch(entry -> !entry.toString().contains("human prompt")));
    }

    @Test
    void journalWritesTheLegacyOutcomeShapeAndOmitsAnAbsentRejectionCode() {
        final var journal = new BestieJournal(home.resolve("state"));
        try (final var nulls = mapper.as(JsonMapper.Configuring.class)
                .orElseThrow()
                .serializeNulls()
                .build()) {
            final var receipts = new BestieForegroundReceipts(journal, nulls);
            for (final var result : List.of(
                    complete("complete"),
                    BestieForegroundReceipts.Result.rejected("unexplained", null),
                    BestieForegroundReceipts.Result.rejected(
                            "busy", BestieForegroundReceipts.RejectionReason.FOREGROUND_BUSY))) {
                assertEquals(result, receipts.execute(result.requestId(), input(), () -> result));
                final var entry = journal.snapshot().entries().stream()
                        .filter(it -> it.transactionId().equals(hash("foreground-web-outcome:" + result.requestId())))
                        .findFirst()
                        .orElseThrow();
                assertEquals(
                        result.jsonValue(),
                        mapper.fromBytes(
                                Object.class, journal.readBlob(entry.digests().getFirst())));
                assertEquals(result, receipts.inspect(result.requestId(), input()));
            }
        }
    }

    @Test
    void replaysLegacyOutcomesUsingTheClaimIdentityAndBoundedRejectionCodes() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var receipts = new BestieForegroundReceipts(journal, mapper);
        seedLegacy(journal, "complete", """
                {"requestId":"old-id","status":"complete","sessionId":"owned-session","assistantTexts":["assistant answer"]}
                """);
        seedLegacy(journal, "busy", """
                {"status":"rejected","sessionId":"","assistantTexts":[],"rejectionReason":"foreground-busy"}
                """);
        seedLegacy(journal, "unknown", """
                {"requestId":42,"status":"rejected","sessionId":"","assistantTexts":[],"rejectionReason":{"future":true}}
                """);
        assertEquals(complete("complete"), receipts.execute("complete", input(), () -> fail("Do not dispatch")));
        assertEquals(
                BestieForegroundReceipts.Result.rejected(
                        "busy", BestieForegroundReceipts.RejectionReason.FOREGROUND_BUSY),
                receipts.inspect("busy", input()));
        assertEquals(BestieForegroundReceipts.Result.rejected("unknown", null), receipts.inspect("unknown", input()));
    }

    @Test
    void malformedLegacyOutcomesStayUncertainWithoutRedispatch() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var receipts = new BestieForegroundReceipts(journal, mapper);
        final var prefix = "{\"status\":\"complete\",\"sessionId\":\"owned-session\",";
        final var malformed = List.of(
                prefix + "\"assistantTexts\":[123]}",
                prefix + "\"assistantTexts\":[null]}",
                prefix + "\"assistantTexts\":[],\"status\":\"rejected\"}",
                prefix + "\"assistantTexts\":[],\"extra\":{\"nested\":null}}",
                prefix + "\"assistantTexts\":[],\"rejectionReason\":null}",
                prefix + "\"assistantTexts\":[]} true",
                "{\"status\":5,\"sessionId\":\"owned-session\",\"assistantTexts\":[]}",
                "{\"status\":\"complete\",\"assistantTexts\":[]}");
        for (int i = 0; i < malformed.size(); i++) {
            final var id = "malformed-" + i;
            seedLegacy(journal, id, malformed.get(i));
            assertEquals(
                    "uncertain",
                    receipts.execute(id, input(), () -> fail("Do not dispatch")).status(),
                    malformed.get(i));
        }
    }

    private void seedLegacy(final BestieJournal journal, final String id, final String outcome) {
        final var binding = hash(mapper.toString(Map.of(
                "arguments",
                Arrays.asList("human prompt", "true", null, "project", "/work", "provider", "model", null))));
        journal.commit(
                hash("foreground-web-claim:" + id),
                journal.snapshot().revision(),
                "foreground-web-claim",
                binding,
                id.getBytes(UTF_8));
        journal.commit(
                hash("foreground-web-outcome:" + id),
                journal.snapshot().revision(),
                "foreground-web-outcome",
                binding,
                outcome.getBytes(UTF_8));
    }

    private static String hash(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void everyCliArgumentIsBoundToTheRequestIdentity() {
        final var receipts = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        receipts.execute("request", input(), () -> complete("request"));
        final var variants = List.of(
                new BestieForegroundCommand.Conf(
                        "different", true, null, "project", "/work", "provider", "model", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, "session", "project", "/work", "provider", "model", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "other", "/work", "provider", "model", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/other", "provider", "model", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "other", "model", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "provider", "other", null, null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "provider", "model", "remember", null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "provider", "model", "", null),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "provider", "model", null, "persona"),
                new BestieForegroundCommand.Conf(
                        "human prompt", true, null, "project", "/work", "provider", "model", null, ""));
        for (final var variant : variants) {
            assertThrows(
                    BestieForegroundReceipts.InputMismatchException.class,
                    () -> receipts.execute("request", variant, () -> fail("Mismatched input must not dispatch")));
            assertThrows(
                    BestieForegroundReceipts.InputMismatchException.class, () -> receipts.inspect("request", variant));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> receipts.execute(
                        "request",
                        new BestieForegroundCommand.Conf(
                                "human prompt", false, null, null, null, null, null, null, null),
                        () -> fail("No human consent")));
    }

    @Test
    void namedPersonaIsDurablyBoundAndCannotBeChangedOrRemovedOnRetry() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var named = new BestieForegroundCommand.Conf(
                "human prompt", true, null, "project", "/work", "provider", "model", null, "persona");
        final var receipts = new BestieForegroundReceipts(journal, mapper);
        final var result = receipts.execute("named-request", named, () -> complete("named-request"));
        journal.checkpoint();
        final var reopened = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        assertEquals(
                result, reopened.execute("named-request", named, () -> fail("Named profile retry must not replay")));
        assertThrows(
                BestieForegroundReceipts.InputMismatchException.class,
                () -> reopened.execute("named-request", input(), () -> fail("Cannot remove the persona")));
        final var changed = new BestieForegroundCommand.Conf(
                "human prompt", true, null, "project", "/work", "provider", "model", null, "other-persona");
        assertThrows(
                BestieForegroundReceipts.InputMismatchException.class,
                () -> reopened.inspect("named-request", changed));
    }

    @Test
    void uncertainAndInterruptedOutcomesAreNeverReplayed() {
        final var receipts = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        assertEquals(
                "uncertain",
                receipts.execute("failed", input(), () -> {
                            throw new IllegalStateException("secret provider error");
                        })
                        .status());
        assertThrows(
                AssertionError.class,
                () -> receipts.execute("crashed", input(), () -> {
                    throw new AssertionError("Simulated process interruption before publishing outcome");
                }));
        for (final var id : List.of("failed", "crashed")) {
            final var restarted = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
            assertEquals(
                    "uncertain",
                    restarted
                            .execute(id, input(), () -> fail("Must not replay"))
                            .status());
        }
    }

    @Test
    void purgingAllBlobsDoesNotEraseDispatchFenceOrInputBinding() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var receipts = new BestieForegroundReceipts(journal, mapper);
        receipts.execute("request", input(), () -> complete("request"));
        final var digests = journal.snapshot().entries().stream()
                .flatMap(entry -> entry.digests().stream())
                .toList();
        journal.purge("purge", journal.snapshot().revision(), Set.copyOf(digests));
        journal.checkpoint();
        final var reopened = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        assertEquals(
                "uncertain",
                reopened.execute("request", input(), () -> fail("Purging cannot rebill"))
                        .status());
        assertThrows(
                BestieForegroundReceipts.InputMismatchException.class,
                () -> reopened.execute(
                        "request",
                        new BestieForegroundCommand.Conf("changed", true, null, null, null, null, null, null, null),
                        () -> fail("Purging cannot reset identity")));
    }

    @Test
    void twoAdaptersCannotReplayAnInFlightClaim() throws Exception {
        final var receipts = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        final var competitor = new BestieForegroundReceipts(new BestieJournal(home.resolve("state")), mapper);
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var first = executor.submit(() -> receipts.execute("request", input(), () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return complete("request");
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(
                        "uncertain",
                        competitor
                                .execute("request", input(), () -> fail("In-flight dispatch"))
                                .status());
            } finally {
                release.countDown();
            }
            assertEquals(complete("request"), first.get(5, TimeUnit.SECONDS));
            assertEquals(complete("request"), competitor.inspect("request", input()));
        }
    }

    @Test
    void journalFailureBeforeClaimAcknowledgmentCannotDispatch() {
        final var path = home.resolve("state");
        new BestieJournal(path).snapshot();
        final var broken = new BestieJournal(path, directory -> {
            if (directory.getFileName().toString().equals("blobs")) {
                throw new IOException("Durability unavailable");
            }
        });
        final var receipts = new BestieForegroundReceipts(broken, mapper);
        assertEquals(
                "uncertain",
                receipts.execute("request", input(), () -> fail("Unacknowledged fence"))
                        .status());
    }

    @Test
    void optionalRuntimeIsNotResolvedByConstructionOrReceiptInspection() {
        final var journal = new BestieJournal(home.resolve("state"));
        final var calls = new AtomicInteger();
        final var chat = new BestieForegroundChat(new BestieForegroundReceipts(journal, mapper), () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("Optional runtime absent");
        });
        assertEquals("absent", chat.inspect("request", input()).status());
        assertEquals(0, calls.get());
        assertEquals(0, journal.snapshot().revision());
        assertEquals("uncertain", chat.send("request", input()).status());
        assertEquals("uncertain", chat.send("request", input()).status());
        assertEquals(1, calls.get());
    }
}
