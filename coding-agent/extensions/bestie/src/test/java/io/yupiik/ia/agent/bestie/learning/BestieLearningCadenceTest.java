/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieLearningCadenceTest {
    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(longs = {3600, 86400})
    void opportunitiesSurviveRestartAndCoalesceMissedIntervals(final long seconds) {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var interval = Duration.ofSeconds(seconds);
            final var start = support.clock().millis();
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, interval).reserve(true));
            final var revision = records.revision();
            assertEquals(
                    BestieLearningCadence.Admission.NOT_DUE,
                    cadence(support, records, interval).reserve(true));
            assertEquals(revision, records.revision(), "Inspection before due must not write");
            support.clock().set(start + interval.toMillis() - 1);
            assertEquals(
                    BestieLearningCadence.Admission.NOT_DUE,
                    cadence(support, records, interval).reserve(true));
            support.clock().set(start + interval.toMillis());
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, interval).reserve(true));
            support.clock().set(start + interval.toMillis() * 5);
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, interval).reserve(true));
            assertEquals(
                    BestieLearningCadence.Admission.NOT_DUE,
                    cadence(support, records, interval).reserve(true));
            assertEquals(revision + 2, records.revision(), "Missed opportunities never create catch-up batches");
        }
    }

    @Test
    void explicitBatchCannotReopenScheduledAllowanceAfterRollbackOrIntervalChange() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            support.clock().set(100_000);
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, Duration.ofDays(1)).reserve(true));
            support.clock().set(1_000);
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, Duration.ofMinutes(1)).reserve(false));
            assertEquals(
                    BestieLearningCadence.Admission.NOT_DUE,
                    cadence(support, records, Duration.ofMinutes(1)).reserve(true));
            support.clock().set(100_000 + Duration.ofDays(1).toMillis());
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, Duration.ofMinutes(1)).reserve(true));
        }
    }

    @Test
    void competingLifecycleInstancesReserveOnlyOneScheduledOpportunity() throws Exception {
        try (final var support = new ArtifactTestSupport(home);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var start = new CountDownLatch(1);
            final var futures = new ArrayList<Future<BestieLearningCadence.Admission>>();
            for (var index = 0; index < 8; index++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return cadence(support, records, Duration.ofHours(1)).reserve(true);
                }));
            }

            start.countDown();
            var admitted = 0;
            for (final var future : futures) {
                final var result = future.get(10, TimeUnit.SECONDS);
                if (result == BestieLearningCadence.Admission.RESERVED) {
                    admitted++;
                }
            }
            assertEquals(1, admitted);
            assertEquals(1, records.revision());
        }
    }

    @Test
    void productionLifecycleUsesDurableCadenceWithoutCachingIdleOrGrant() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            final var reviewed = new BestieLearningService.Authorization(
                    "test",
                    true,
                    BestieKnowledgeService.Mode.AUTOMATIC,
                    new KnowledgePolicy.Destination("provider", "synthetic"),
                    2,
                    10000,
                    10000,
                    1,
                    1,
                    128,
                    null,
                    0);
            final var authority = new BestieLearningAuthority(records, support.clock(), () -> reviewed);
            authority.authorize(
                    "consent",
                    records.revision(),
                    "owner",
                    reviewed,
                    support.clock().instant().plus(Duration.ofDays(1)));
            final var idle = new AtomicReference<>(BestieLearningLifecycle.Idle.IDLE);
            final Supplier<BestieLearningLifecycle> restart = () -> new BestieLearningLifecycle(
                    records,
                    new LearningSources(records, support.mapper()),
                    new BestieKnowledgeService(records),
                    support.mapper(),
                    support.clock(),
                    home.resolve("learner.lock"),
                    authority,
                    (request, dispatch) -> {
                        throw new AssertionError("No eligible source");
                    },
                    () -> BestieLearningLifecycle.Idle.UNKNOWN,
                    Duration.ofHours(1));
            assertEquals(0, restart.get().idleTick(idle::get).calls());
            assertEquals(List.of("not-due"), restart.get().idleTick(idle::get).reasons());
            idle.set(BestieLearningLifecycle.Idle.BUSY);
            assertEquals(
                    List.of("not-idle-or-unknown"),
                    restart.get().tick(idle::get).reasons());
            idle.set(BestieLearningLifecycle.Idle.IDLE);
            assertEquals(0, restart.get().tick(idle::get).calls(), "Explicit batch bypasses cadence only");
            authority.revoke("revoke", records.revision(), "owner");
            assertEquals(
                    List.of("not-authorized"), restart.get().tick(idle::get).reasons());
        }
    }

    @Test
    void anotherJvmCannotRecreateConsumedOpportunity() throws Exception {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, Duration.ofHours(1)).reserve(true));
            final var child = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-XX:ActiveProcessorCount=2",
                            "-XX:TieredStopAtLevel=1",
                            "-XX:+UseSerialGC",
                            "-cp",
                            System.getProperty("java.class.path"),
                            BestieLearningCadenceTest.class.getName(),
                            home.toString())
                    .inheritIO()
                    .start();
            try {
                assertTrue(child.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                }
            }
            assertEquals(1, records.revision());
        }
    }

    @Test
    void purgedOrInvalidCadenceNeverBecomesFreshPermission() {
        try (final var support = new ArtifactTestSupport(home)) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            assertEquals(
                    BestieLearningCadence.Admission.RESERVED,
                    cadence(support, records, Duration.ofHours(1)).reserve(true));
            final var entry = records.entries("learning-cadence").getLast();
            records.purge("purge", records.revision(), Set.copyOf(entry.digests()));
            assertThrows(
                    BestieJournal.JournalException.class,
                    () -> cadence(support, records, Duration.ofHours(1)).reserve(true));
            assertThrows(IllegalArgumentException.class, () -> new BestieLearningCadence.State(2, 1, 2));
            assertThrows(IllegalArgumentException.class, () -> new BestieLearningCadence.State(1, 2, 2));
            assertThrows(IllegalArgumentException.class, () -> cadence(support, records, Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> cadence(support, records, Duration.ofDays(2)));
        }
    }

    private BestieLearningCadence cadence(
            final ArtifactTestSupport support, final KnowledgeRecords records, final Duration interval) {
        return new BestieLearningCadence(records, support.clock(), interval);
    }

    public static void main(final String[] args) {
        try (final var support = new ArtifactTestSupport(Path.of(args[0]))) {
            final var records = new KnowledgeRecords(support.journal(), support.mapper());
            if (new BestieLearningCadence(records, support.clock(), Duration.ofHours(1)).reserve(true)
                    != BestieLearningCadence.Admission.NOT_DUE) {
                throw new IllegalStateException("Consumed opportunity revived across JVM restart");
            }
        }
    }
}
