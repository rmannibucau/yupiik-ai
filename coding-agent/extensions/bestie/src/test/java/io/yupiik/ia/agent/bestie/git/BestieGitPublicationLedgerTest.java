/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger.Intent;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger.Limits;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger.State;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieGitPublicationLedgerTest {
    @TempDir
    Path home;

    @Test
    void intentPrecedesOneDispatchAndLostReplyNeverPermitsRedispatch() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var intent = intent("operation", "refs/heads/topic");
            final var limits = limits(support, 2);
            assertEquals(
                    State.RESERVED,
                    ledger.reserve(intent, limits, revision(support)).state());
            final var dispatch = ledger.begin(intent, body(), revision(support));
            assertEquals(intent, dispatch.intent());
            assertArrayEquals(body(), dispatch.takeBody());
            assertThrows(IllegalStateException.class, dispatch::takeBody);
            final var restarted = ledger(support);
            assertEquals(
                    State.UNCERTAIN,
                    restarted.inspect("run").publications().get("operation").state());
            assertThrows(
                    IllegalStateException.class,
                    () -> restarted.begin(intent("operation", "refs/heads/topic"), body(), revision(support)));
            assertEquals(State.UNCERTAIN, restarted.reserve(intent, limits, 0).state());
            assertThrows(
                    IllegalStateException.class,
                    () -> restarted.reserve(intent("replacement", "refs/heads/topic"), limits, revision(support)));
            assertThrows(
                    IllegalStateException.class,
                    () -> restarted.confirm(
                            "run", "operation", intent.ref(), intent.expectedOld(), intent.tree(), revision(support)));
            assertEquals(
                    State.UNCERTAIN,
                    restarted.inspect("run").publications().get("operation").state());
            assertEquals(
                    State.CONFIRMED,
                    restarted
                            .confirm(
                                    "run",
                                    "operation",
                                    intent.ref(),
                                    intent.candidate(),
                                    intent.tree(),
                                    revision(support))
                            .state());
            final var after = revision(support);
            assertEquals(
                    State.CONFIRMED,
                    ledger(support)
                            .confirm("run", "operation", intent.ref(), intent.candidate(), intent.tree(), 0)
                            .state());
            assertEquals(after, revision(support), "Exact confirmation replay makes no writes");
            assertThrows(
                    IllegalStateException.class,
                    () -> restarted.begin(intent("operation", "refs/heads/topic"), body(), after));
        }
    }

    @Test
    void concurrentControllersCanGrantOnlyOneDispatch() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            ledger.reserve(intent("operation", "refs/heads/topic"), limits(support, 1), revision(support));
            final var revision = revision(support);
            final var ready = new CountDownLatch(8);
            final var start = new CountDownLatch(1);
            final var permitted = new AtomicInteger();
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            ledger(support).begin(intent("operation", "refs/heads/topic"), body(), revision);
                            permitted.incrementAndGet();
                        } catch (final IllegalStateException expected) {
                            // Current state or journal CAS fences every loser; no automatic retry.
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                for (final var future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }
            }
            assertEquals(1, permitted.get());
        }
    }

    @Test
    void confirmedAndUncertainReservationsConsumeOriginalAllowance() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var limits = limits(support, 2);
            final var first = intent("first", "refs/heads/topic");
            ledger.reserve(first, limits, revision(support));
            ledger.begin(first, body(), revision(support));
            ledger.confirm("run", "first", first.ref(), first.candidate(), first.tree(), revision(support));
            ledger.reserve(intent("second", "refs/heads/topic"), limits, revision(support));
            ledger.begin(intent("second", "refs/heads/topic"), body(), revision(support));
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.reserve(intent("third", "refs/heads/another"), limits, revision(support)));
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.reserve(
                            intent("third", "refs/heads/another"),
                            new Limits(3, limits.deadline()),
                            revision(support)));
            assertEquals(2, ledger(support).inspect("run").publications().size());
        }
    }

    @Test
    void expiryIsDurableAcrossClockRollbackAndDoesNotPreventLateConfirmation() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var limits = limits(support, 2);
            final var first = intent("first", "refs/heads/topic");
            ledger.reserve(first, limits, revision(support));
            ledger.begin(first, body(), revision(support));
            ledger.reserve(intent("second", "refs/heads/other"), limits, revision(support));
            final var before = support.clock().instant();
            support.clock().set(Instant.parse(limits.deadline()).toEpochMilli());
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.begin(intent("second", "refs/heads/other"), body(), revision(support)));
            support.clock().set(before.toEpochMilli());
            assertTrue(ledger(support).inspect("run").expired());
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger(support).begin(intent("second", "refs/heads/other"), body(), revision(support)));
            assertEquals(
                    State.CONFIRMED,
                    ledger.confirm("run", "first", first.ref(), first.candidate(), first.tree(), revision(support))
                            .state());
            assertTrue(ledger.inspect("run").expired());
        }
    }

    @Test
    void exactOperationBindingAndStaleRevisionCannotWrite() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var limits = limits(support, 3);
            ledger.reserve(intent("operation", "refs/heads/topic"), limits, revision(support));
            final var revision = revision(support);
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.reserve(intent("operation", "refs/heads/changed"), limits, revision));
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.reserve(intent("other", "refs/heads/changed"), limits, revision - 1));
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.confirm(
                            "run", "operation", "refs/heads/topic", "b".repeat(40), "c".repeat(40), revision));
            assertEquals(revision, revision(support));
            assertEquals(
                    State.RESERVED,
                    ledger.inspect("run").publications().get("operation").state());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "refs/tags/tag",
                "refs/heads/../main",
                "refs/heads/topic.lock",
                "refs/heads/a//b",
                "refs/heads/a/",
                "--all"
            })
    void unsupportedRefCannotBecomeIntent(final String ref) {
        assertThrows(IllegalStateException.class, () -> intent("operation", ref));
    }

    @Test
    void purgedAccountNeverBecomesFreshAllowance() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var intent = intent("operation", "refs/heads/topic");
            final var limits = limits(support, 1);
            ledger.reserve(intent, limits, revision(support));
            final var state = support.journal().snapshot();
            final var digest = state.entries().getLast().digests().getFirst();
            support.journal().purge("purge", state.revision(), Set.of(digest));
            assertThrows(IllegalStateException.class, () -> ledger(support).inspect("run"));
            assertThrows(IllegalStateException.class, () -> ledger(support).reserve(intent, limits, revision(support)));
        }
    }

    private BestieGitPublicationLedger ledger(final ArtifactTestSupport support) {
        return new BestieGitPublicationLedger(support.journal(), support.mapper(), support.clock());
    }

    private Limits limits(final ArtifactTestSupport support, final int publications) {
        return new Limits(
                publications,
                support.clock().instant().plus(Duration.ofHours(1)).toString());
    }

    private long revision(final ArtifactTestSupport support) {
        return support.journal().snapshot().revision();
    }

    private Intent intent(final String operation, final String ref) {
        return new Intent(
                "run",
                operation,
                "repository",
                ref,
                "a".repeat(40),
                "b".repeat(40),
                "c".repeat(40),
                "d".repeat(64),
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                3);
    }

    private byte[] body() {
        return new byte[] {'a', 'b', 'c'};
    }

    @ParameterizedTest
    @ValueSource(strings = {"repository", "old", "candidate", "tree", "authority", "digest", "bytes"})
    void everyPersistedIdentityIsBoundAtBeginAndReservationReplay(final String field) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var original = intent("operation", "refs/heads/topic");
            final var changed = new Intent(
                    original.run(),
                    original.operation(),
                    field.equals("repository") ? "another" : original.repository(),
                    original.ref(),
                    field.equals("old") ? "e".repeat(40) : original.expectedOld(),
                    field.equals("candidate") ? "e".repeat(40) : original.candidate(),
                    field.equals("tree") ? "e".repeat(40) : original.tree(),
                    field.equals("authority") ? "e".repeat(64) : original.authorityFingerprint(),
                    field.equals("digest") ? "e".repeat(64) : original.requestDigest(),
                    field.equals("bytes") ? 4 : original.requestBytes());
            final var limits = limits(support, 1);
            ledger.reserve(original, limits, revision(support));
            final var before = revision(support);
            assertThrows(IllegalStateException.class, () -> ledger.reserve(changed, limits, before));
            assertThrows(IllegalStateException.class, () -> ledger.begin(changed, body(), before));
            assertEquals(before, revision(support));
            assertEquals(
                    original,
                    ledger(support)
                            .inspect("run")
                            .publications()
                            .get("operation")
                            .intent());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void unsupportedPersistedAccountCannotBecomeFreshAllowance(final int version) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var intent = intent("operation", "refs/heads/topic");
            final var limits = limits(support, 1);
            ledger.reserve(intent, limits, revision(support));
            final var encoded = support.mapper().toString(ledger.inspect("run"));
            final var bad = encoded.replace("\"version\":2", "\"version\":" + version);
            assertNotEquals(encoded, bad);
            support.journal()
                    .commit("unsupported", revision(support), "git-publication-ledger", "run", bad.getBytes(UTF_8));
            final var before = revision(support);
            assertThrows(RuntimeException.class, () -> ledger(support).inspect("run"));
            assertThrows(RuntimeException.class, () -> ledger(support).begin(intent, body(), before));
            assertEquals(before, revision(support));
        }
    }

    @Test
    void alteredBodyOrIntentCannotConsumeReservation() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var intent = intent("operation", "refs/heads/topic");
            ledger.reserve(intent, limits(support, 1), revision(support));
            final var before = revision(support);
            assertThrows(IllegalStateException.class, () -> ledger.begin(intent, new byte[] {'a', 'b'}, before));
            assertThrows(IllegalStateException.class, () -> ledger.begin(intent, new byte[] {'a', 'b', 'd'}, before));
            assertThrows(
                    IllegalStateException.class,
                    () -> ledger.begin(intent("operation", "refs/heads/other"), body(), before));
            assertEquals(before, revision(support));
            assertEquals(
                    State.RESERVED,
                    ledger.inspect("run").publications().get("operation").state());
            final var supplied = body();
            final var dispatch = ledger.begin(intent, supplied, before);
            supplied[0] = '!';
            assertArrayEquals(body(), dispatch.takeBody());
            assertThrows(IllegalStateException.class, () -> ledger(support).begin(intent, body(), revision(support)));
        }
    }

    @Test
    void lostUnconsumedHandoffRemainsUncertainAndHasOnlyOneConsumer() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var ledger = ledger(support);
            final var intent = intent("operation", "refs/heads/topic");
            ledger.reserve(intent, limits(support, 1), revision(support));
            final var dispatch = ledger.begin(intent, body(), revision(support));
            assertThrows(IllegalStateException.class, () -> ledger(support).begin(intent, body(), revision(support)));
            final var consumed = new AtomicInteger();
            try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                final var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    futures.add(executor.submit(() -> {
                        try {
                            assertArrayEquals(body(), dispatch.takeBody());
                            consumed.incrementAndGet();
                        } catch (final IllegalStateException expected) {
                            // The handoff can be consumed only once, independently of journal replay.
                        }
                    }));
                }
                for (final var future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }
            }
            assertEquals(1, consumed.get());
            assertEquals(
                    State.UNCERTAIN,
                    ledger(support)
                            .inspect("run")
                            .publications()
                            .get("operation")
                            .state());
        }
    }
}
