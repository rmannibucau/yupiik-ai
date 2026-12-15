/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ServiceAdmissionGateCoherentReadTest {
    @TempDir
    Path root;

    private ArtifactTestSupport json;
    private Path journalPath;
    private BestieJournal journal;
    private ServiceAdmissionGate gate;
    private final AtomicInteger syncs = new AtomicInteger();

    @BeforeEach
    void open() {
        json = new ArtifactTestSupport(root.resolve("mapper"));
        final var home = root.resolve("home");
        journalPath = home.resolve("state/journal");
        journal = new BestieJournal(journalPath, path -> {
            syncs.incrementAndGet();
            try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
        gate = new ServiceAdmissionGate(home, journal, json.mapper());
        journal.snapshot(); // Provision before counting ordinary read boundaries.
    }

    @AfterEach
    void close() {
        json.close();
    }

    @Test
    void absentLiveAndFencedStatesUseOneOrdinaryReadInsteadOfTwo() {
        syncs.set(0);
        assertEquals(new ServiceAdmissionGate.State(0, "", false, "", false), gate.state());
        assertEquals(4, syncs.get(), "Absent state retains all ordinary namespace barriers");

        for (final var expected : List.of(
                new ServiceAdmissionGate.State(1, "live", false, "", false),
                new ServiceAdmissionGate.State(2, "live", true, "request", false),
                new ServiceAdmissionGate.State(3, "live", true, "request", true))) {
            final var body = expected.generation() + "\n" + expected.fenced() + "\n" + expected.request() + "\n"
                    + expected.closed();
            put("service-control", body);

            // Execute the previous snapshot + readBlob pattern as the operation-count baseline.
            syncs.set(0);
            final var latest = journal.snapshot().entries().stream()
                    .filter(entry -> entry.kind().equals("service-control"))
                    .max(Comparator.comparingLong(BestieJournal.Entry::sequence))
                    .orElseThrow();
            assertEquals(body, new String(journal.readBlob(latest.digests().getFirst()), StandardCharsets.US_ASCII));
            assertEquals(8, syncs.get(), "Previous two ordinary locked recoveries");

            for (var call = 0; call < 2; call++) {
                syncs.set(0);
                assertEquals(expected, gate.state());
                assertEquals(4, syncs.get(), "Each call freshly retains one complete set of namespace barriers");
            }
        }
    }

    @Test
    void nextCallSeesIndependentWriterAndUsesLatestServiceSequence() {
        final var live = put("service-control", "first\nfalse\n\nfalse");
        assertEquals(new ServiceAdmissionGate.State(live.sequence(), "first", false, "", false), gate.state());

        final var writer = new BestieJournal(journalPath);
        final var fenced = writer.commit(
                "external",
                writer.snapshot().revision(),
                "service-control",
                "other",
                bytes("second\ntrue\nstop\ntrue"));
        put("unselected", "later unrelated content");
        syncs.set(0);
        assertEquals(new ServiceAdmissionGate.State(fenced.sequence(), "second", true, "stop", true), gate.state());
        assertEquals(4, syncs.get());
    }

    @Test
    void excludedLatestCannotFallBackToOlderLiveAuthority() {
        put("service-control", "older\nfalse\n\nfalse");
        final var latest = put("service-control", "latest\ntrue\nstop\ntrue");
        assertEquals(latest.sequence(), gate.state().revision());
        journal.purge("purge", journal.snapshot().revision(), Set.copyOf(latest.digests()));

        final var failure = assertThrows(BestieJournal.JournalException.class, gate::state);
        assertEquals("revoked", failure.code());
        assertThrows(BestieJournal.JournalException.class, gate::state);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "latest\ntrue\nstop",
                "latest\ntrue\nstop\ntrue\n",
                "\ntrue\nstop\ntrue",
                "bad generation\ntrue\nstop\ntrue",
                "latest\nTRUE\nstop\ntrue",
                "latest\ntrue\nbad request\ntrue",
                "latest\ntrue\nstop\nTRUE",
                "latest\nfalse\nstop\ntrue"
            })
    void malformedLatestCannotFallBackToOlderLiveAuthority(final String malformed) {
        put("service-control", "older\nfalse\n\nfalse");
        assertEquals("older", gate.state().generation());
        put("service-control", malformed);

        final var failure = assertThrows(IllegalStateException.class, gate::state);
        assertEquals("Invalid service authority", failure.getMessage());
    }

    @Test
    void missingLatestBlobCannotFallBackToOlderLiveAuthority() throws Exception {
        put("service-control", "older\nfalse\n\nfalse");
        final var latest = put("service-control", "latest\ntrue\nstop\ntrue");
        assertEquals(latest.sequence(), gate.state().revision());
        Files.delete(blob(latest));
        assertThrows(BestieJournal.JournalException.class, gate::state);
    }

    @Test
    void admissionStateIgnoresUnselectedLiveCorruption() throws Exception {
        put("service-control", "live\nfalse\n\nfalse");
        final var unrelated = put("unselected", "original");
        assertEquals("live", gate.state().generation());
        Files.write(blob(unrelated), bytes("corrupted"));
        assertEquals("live", gate.state().generation());
        assertThrows(BestieJournal.JournalException.class, journal::verifyIntegrity);
    }

    @Test
    void ordinaryRecoveryStillRepairsInterruptedAppend() throws Exception {
        final var live = put("service-control", "live\nfalse\n\nfalse");
        final var path = journalPath.resolve("journal.bin");
        final var size = Files.size(path);
        Files.write(path, new byte[] {0, 1, 2}, StandardOpenOption.APPEND);

        assertEquals(new ServiceAdmissionGate.State(live.sequence(), "live", false, "", false), gate.state());
        assertEquals(size, Files.size(path));
    }

    private BestieJournal.Entry put(final String kind, final String body) {
        return journal.commit(UUID.randomUUID().toString(), journal.snapshot().revision(), kind, "home", bytes(body));
    }

    private Path blob(final BestieJournal.Entry entry) {
        return journalPath.resolve("blobs").resolve(entry.digests().getFirst());
    }

    private byte[] bytes(final String body) {
        return body.getBytes(StandardCharsets.US_ASCII);
    }
}
