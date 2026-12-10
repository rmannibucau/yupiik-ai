/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieGitReadOnlyReceiptTest {
    @TempDir
    Path home;

    @Test
    void effectCheckReadsReceiptsOnceAndNextCallObservesIndependentWriter() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var syncs = new AtomicInteger();
            final var journal = new BestieJournal(home.resolve("state/journal"), path -> {
                syncs.incrementAndGet();
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            final var records = new KnowledgeRecords(journal, fixture.mapper);
            final var run = run(spec(fixture), "attempt");
            // Establish the ordinary recovery cost without replacing any durability operation.
            records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
            syncs.set(0);
            records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
            final var recoverySyncs = syncs.get();
            assertTrue(recoverySyncs > 0);
            try (final var service = new BestieGitService(
                    home,
                    policy(fixture),
                    new SecretRegistry(null, List.of(), null, List.of()),
                    Clock.systemUTC(),
                    null,
                    records,
                    fixture.gate,
                    new BestieGitPublicationLedger(journal, fixture.mapper, Clock.systemUTC()),
                    () -> {
                        throw new AssertionError("Read must not construct publisher");
                    })) {
                syncs.set(0);
                assertTrue(service.attemptEffectsResolved(run));
                assertEquals(2 * recoverySyncs, syncs.get(), "One effect view and one resource view");
                put(
                        fixture,
                        run.attempt(),
                        new BestieGitReadOnlyReceipt(
                                1,
                                identity(run),
                                "session",
                                "selection",
                                "scope",
                                BestieGitReadOnlyReceipt.State.PENDING));
                assertFalse(service.attemptEffectsResolved(run), "No cross-call authority cache");
                final var entry =
                        fixture.records.entries(BestieGitReadOnlyReceipt.KIND).getLast();
                fixture.journal.purge(
                        KnowledgeRecords.transaction(), fixture.records.revision(), Set.copyOf(entry.digests()));
                assertThrows(
                        RuntimeException.class,
                        () -> service.attemptEffectsResolved(run),
                        "Excluded latest receipt must not fall back to absent authority");
            }
        }
    }

    @Test
    void actualReadOnlyScopeHasIndependentPendingDebtThenPositiveDrainSurvivesRestart() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = service(fixture)) {
                fixture.bind(session, run);
                assertTrue(service.attemptEffectsResolved(run), "No Git ever opened");
                final var handoff = service.open(run, session.id(), () -> {});
                final var pending = receipt(fixture, run);
                assertEquals(BestieGitReadOnlyReceipt.State.PENDING, pending.state());
                assertEquals(session.id(), pending.session());
                assertEquals(handoff.username(), pending.scopeUsername());
                assertEquals(identity(run), pending.invocation());
                assertFalse(service.attemptEffectsResolved(run));
                assertFalse(service.attemptResourcesDrained(run));
                // The actual capability cannot forward receive-pack, not merely a policy label.
                assertTrue(request(handoff).startsWith("HTTP/1.1 403"));
                assertThrows(SecurityException.class, () -> service.closeInvocation(run, "another-session"));
                assertThrows(
                        SecurityException.class,
                        () -> service.closeInvocation(withIdentity(run, "generation"), session.id()));
                assertFalse(service.attemptEffectsResolved(run));
                service.closeInvocation(run, session.id());
                awaitEffects(service, run);
                assertTrue(service.attemptResourcesDrained(run));
                final var settled = receipt(fixture, run);
                assertEquals(BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY, settled.state());
                assertEquals(pending.selectionFingerprint(), settled.selectionFingerprint());
                try (final var restarted = service(fixture)) {
                    assertTrue(restarted.attemptEffectsResolved(run));
                    assertFalse(restarted.attemptEffectsResolved(withIdentity(run, "generation")));
                    assertThrows(SecurityException.class, () -> restarted.closeInvocation(run, session.id()));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "generation", "boot", "pid", "start"})
    void exactInvocationIdentityIsRequiredLiveAndDurably(final String mutation) throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = service(fixture)) {
                fixture.bind(session, run);
                service.open(run, session.id(), () -> {});
                service.closeAttempt(run.attempt());
                awaitEffects(service, run);
                final var wrong = withIdentity(run, mutation);
                assertFalse(service.attemptEffectsResolved(wrong));
                try (final var restarted = service(fixture)) {
                    assertFalse(restarted.attemptEffectsResolved(wrong));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"session", "scope", "selection", "identity"})
    void durableSubstitutionCannotOverrideRetainedActualInvocation(final String mutation) throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = service(fixture)) {
                fixture.bind(session, run);
                service.open(run, session.id(), () -> {});
                final var pending = receipt(fixture, run);
                put(
                        fixture,
                        run.attempt(),
                        new BestieGitReadOnlyReceipt(
                                1,
                                mutation.equals("identity")
                                        ? identity(withIdentity(run, "generation"))
                                        : pending.invocation(),
                                mutation.equals("session") ? "other" : pending.session(),
                                mutation.equals("selection") ? "other" : pending.selectionFingerprint(),
                                mutation.equals("scope") ? "other" : pending.scopeUsername(),
                                BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY));
                service.closeAttempt(run.attempt());
                assertFalse(service.attemptEffectsResolved(run));
                // A wrong live scope receipt cannot be silently rewritten into proof by close/fence.
                service.fenceAll();
                assertFalse(service.attemptEffectsResolved(run));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource-only", "lost-pending"})
    void resourceDrainAndLostPendingHandlesNeverBecomeEffectProof(final String mode) throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var run = run(spec(fixture), "attempt");
            fixture.records.commit(
                    KnowledgeRecords.transaction(),
                    fixture.records.revision(),
                    BestieGitResourceReceipt.KIND,
                    run.attempt(),
                    new BestieGitResourceReceipt(1, identity(run), true));
            if (mode.equals("lost-pending")) {
                put(
                        fixture,
                        run.attempt(),
                        new BestieGitReadOnlyReceipt(
                                1,
                                identity(run),
                                "session",
                                "selection",
                                "scope",
                                BestieGitReadOnlyReceipt.State.PENDING));
            }
            try (final var service = service(fixture)) {
                assertTrue(service.attemptResourcesDrained(run));
                assertFalse(service.attemptEffectsResolved(run));
                service.closeAttempt(run.attempt());
                service.closeRun(run.id());
                service.fenceAll();
                assertFalse(service.attemptEffectsResolved(run));
                if (mode.equals("resource-only")) {
                    assertTrue(
                            fixture.records
                                    .readView(Set.of(BestieGitReadOnlyReceipt.KIND))
                                    .entries(BestieGitReadOnlyReceipt.KIND)
                                    .isEmpty(),
                            "Never backfill an effect receipt");
                }
            }
            try (final var restarted = service(fixture)) {
                assertFalse(restarted.attemptEffectsResolved(run));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allocationAuthorityDenialRetainsPartialDebtOrProvesFullyAllocatedReadOnlyDrain(final boolean partial)
            throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            final var checks = new AtomicInteger();
            try (final var session = fixture.open(spec);
                    final var service = service(fixture)) {
                fixture.bind(session, run);
                assertThrows(
                        RuntimeException.class,
                        () -> service.open(run, session.id(), () -> {
                            if (checks.incrementAndGet() > 1) {
                                final var pending = receipt(fixture, run);
                                assertEquals(BestieGitReadOnlyReceipt.State.PENDING, pending.state());
                                if (partial || pending.scopeUsername() != null) {
                                    throw new SecurityException("Fixture allocation authority denial");
                                }
                            }
                        }));
                assertTrue(checks.get() > 1);
                if (partial) {
                    assertNull(receipt(fixture, run).scopeUsername());
                    assertFalse(service.attemptEffectsResolved(run));
                    assertFalse(service.attemptResourcesDrained(run));
                } else {
                    awaitEffects(service, run);
                    assertTrue(service.attemptResourcesDrained(run));
                }
                try (final var restarted = service(fixture)) {
                    assertEquals(!partial, restarted.attemptEffectsResolved(run));
                }
            }
        }
    }

    @Test
    void purgedPendingReceiptCannotBeRecreatedFromLiveHandlesOrResourceDrain() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            try (final var session = fixture.open(spec)) {
                final var service = service(fixture);
                try {
                    fixture.bind(session, run);
                    service.open(run, session.id(), () -> {});
                    final var view = fixture.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
                    final var entries = view.entries(BestieGitReadOnlyReceipt.KIND);
                    fixture.records.purge(
                            KnowledgeRecords.transaction(),
                            fixture.records.revision(),
                            entries.stream()
                                    .flatMap(entry -> entry.digests().stream())
                                    .collect(toSet()));
                    assertThrows(BestieJournal.JournalException.class, () -> service.attemptEffectsResolved(run));
                    assertThrows(
                            BestieJournal.JournalException.class, () -> service.closeInvocation(run, session.id()));
                    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                        while (!service.attemptResourcesDrained(run)) {
                            Thread.yield();
                        }
                    });
                    assertThrows(BestieJournal.JournalException.class, () -> service.attemptEffectsResolved(run));
                    assertEquals(
                            entries,
                            fixture.records
                                    .readView(Set.of(BestieGitReadOnlyReceipt.KIND))
                                    .entries(BestieGitReadOnlyReceipt.KIND),
                            "No replacement receipt may be published");
                    try (final var restarted = service(fixture)) {
                        assertTrue(restarted.attemptResourcesDrained(run));
                        assertThrows(BestieJournal.JournalException.class, () -> restarted.attemptEffectsResolved(run));
                    }
                } finally {
                    // Fencing still revokes the handles, but cannot restore purged authority proof.
                    assertThrows(BestieJournal.JournalException.class, service::close);
                }
            }
        }
    }

    @Test
    void relayCloseFailureIsStickyEffectUncertainty() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var spec = spec(fixture);
            final var run = run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = service(fixture)) {
                fixture.bind(session, run);
                final var handoff = service.open(run, session.id(), () -> {});
                final var endpoint = Path.of(handoff.socket());
                final var original = endpoint.resolveSibling("original");
                Files.move(endpoint, original);
                Files.writeString(endpoint, "replacement");
                service.closeAttempt(run.attempt());
                assertFalse(service.attemptResourcesDrained(run));
                assertFalse(service.attemptEffectsResolved(run));
                Files.delete(endpoint);
                Files.move(original, endpoint);
                service.closeAttempt(run.attempt());
                service.fenceAll();
                assertFalse(service.attemptEffectsResolved(run));
                assertEquals(
                        BestieGitReadOnlyReceipt.State.PENDING,
                        receipt(fixture, run).state());
                try (final var restarted = service(fixture)) {
                    assertFalse(restarted.attemptEffectsResolved(run));
                }
            }
        }
    }

    private static void awaitEffects(final BestieGitService service, final Run run) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (!service.attemptEffectsResolved(run)) {
                Thread.yield(); // Actual executor/relay termination is asynchronous; no sleeps or forced proof.
            }
        });
    }

    private static BestieGitReadOnlyReceipt receipt(final BestieGitMembershipTest.Fixture fixture, final Run run) {
        final var view = fixture.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
        final var entry = view.entries(BestieGitReadOnlyReceipt.KIND).reversed().stream()
                .filter(e -> e.entityId().equals(run.attempt()))
                .findFirst()
                .orElseThrow();
        return view.read(entry, BestieGitReadOnlyReceipt.class);
    }

    private static void put(
            final BestieGitMembershipTest.Fixture fixture,
            final String attempt,
            final BestieGitReadOnlyReceipt receipt) {
        fixture.records.commit(
                KnowledgeRecords.transaction(),
                fixture.records.revision(),
                BestieGitReadOnlyReceipt.KIND,
                attempt,
                receipt);
    }

    private BestieGitService service(final BestieGitMembershipTest.Fixture fixture) {
        return new BestieGitService(
                home,
                policy(fixture),
                new SecretRegistry(null, List.of(), null, List.of()),
                Clock.systemUTC(),
                null,
                fixture.records,
                fixture.gate,
                new BestieGitPublicationLedger(fixture.journal, fixture.mapper, Clock.systemUTC()),
                () -> {
                    throw new AssertionError("Read must not construct publisher");
                });
    }

    private static BestieGitPolicy policy(final BestieGitMembershipTest.Fixture fixture) {
        return new BestieGitPolicy(
                () -> new BestieConfigurationService.Resolved(
                        Map.of(
                                "bestie",
                                Map.of(
                                        "git",
                                                Map.of(
                                                        "privateBridge",
                                                        true,
                                                        "grants",
                                                        Map.of(
                                                                "origin",
                                                                Map.of(
                                                                        "revision",
                                                                        "v1",
                                                                        "enabled",
                                                                        true,
                                                                        "alias",
                                                                        "origin",
                                                                        "upstream",
                                                                        "https://127.0.0.1/repo.git",
                                                                        "permission",
                                                                        "read",
                                                                        "anonymous",
                                                                        true))),
                                        "executionPolicies", Map.of("policy", Map.of("gitGrants", List.of("origin"))))),
                        Map.of(),
                        null,
                        null,
                        null),
                () -> {
                    throw new AssertionError("No vault");
                },
                fixture.mapper);
    }

    private static BestieGitPolicy.Grant grant() {
        return new BestieGitPolicy.Grant(
                "v1", true, "origin", "https://127.0.0.1/repo.git", "read", true, null, null, null);
    }

    private static RunSpec spec(final BestieGitMembershipTest.Fixture fixture) {
        final var task = fixture.mapper.fromString(TaskDefinition.class, """
            {"name":"fixture","agent":"agent","project":"project","prompt":"read git",
             "executionPolicy":"policy","mode":"build","modelRef":"$fixture/model",
             "restrictions":{"tools":["bash"],"gitGrants":["origin"]},
             "limits":{"maxDuration":"PT5M","maxInvocationDuration":"PT1M","maxModelRoundsPerInvocation":1,
                       "maxRequests":1,"maxInputTokens":1,"maxOutputTokens":1,"maxToolCalls":1,
                       "maxResultBytes":1024,"maxArtifactBytes":1024}}
            """);
        return new RunSpec(
                "definition",
                "t1",
                "c1",
                task,
                Map.of(),
                Map.of(
                        BestieGitPolicy.PIN,
                        fixture.mapper.toString(new BestieGitPolicy.Pin(
                                Map.of("origin", new BestieGitPolicy.Selected(grant(), null))))),
                List.of(),
                Instant.now().toString(),
                null,
                "agent-task",
                null);
    }

    private static Run run(final RunSpec spec, final String attempt) {
        final var now = Instant.now();
        return new Run(
                "run",
                spec,
                "fixture",
                "fixture",
                RunStatus.RUNNING,
                1,
                1,
                true,
                false,
                attempt,
                "boot",
                ProcessHandle.current().pid(),
                now.toString(),
                now.plusSeconds(10).toString(),
                now.plusSeconds(60).toString(),
                null,
                null,
                Map.of(),
                null);
    }

    private static Run withIdentity(final Run run, final String mutation) {
        return new Run(
                mutation.equals("run") ? "other" : run.id(),
                run.spec(),
                run.source(),
                run.intent(),
                run.status(),
                mutation.equals("generation") ? run.generation() + 1 : run.generation(),
                run.invocation(),
                run.claimsHeld(),
                run.cancelRequested(),
                run.attempt(),
                mutation.equals("boot") ? "other" : run.boot(),
                mutation.equals("pid") ? run.pid() + 1 : run.pid(),
                mutation.equals("start") ? "other" : run.processStart(),
                run.leaseUntil(),
                run.invocationDeadline(),
                run.nextEligible(),
                run.outcome(),
                run.checkpoints(),
                run.reason());
    }

    private static BestieGitSessionBinding.InvocationIdentity identity(final Run run) {
        return new BestieGitSessionBinding.InvocationIdentity(
                run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
    }

    private static String request(final BestieGitService.Handoff handoff) throws Exception {
        final var repository = URI.create(handoff.repositories().get("origin"));
        final var auth = Base64.getEncoder()
                .encodeToString((handoff.username() + ":" + handoff.password()).getBytes(StandardCharsets.UTF_8));
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(handoff.socket()));
            final var request = ByteBuffer.wrap(("GET " + repository.getPath()
                            + "/info/refs?service=git-receive-pack HTTP/1.1\r\nHost: " + repository.getRawAuthority()
                            + "\r\nAuthorization: Basic " + auth + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            while (request.hasRemaining()) {
                channel.write(request);
            }
            final var response = ByteBuffer.allocate(4096);
            channel.read(response);
            response.flip();
            return StandardCharsets.US_ASCII.decode(response).toString();
        }
    }
}
