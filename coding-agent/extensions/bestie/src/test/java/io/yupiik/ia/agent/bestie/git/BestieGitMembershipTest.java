/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessions;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieGitMembershipTest {
    @TempDir
    Path home;

    @Test
    void exactFreshBindingWorksWithoutLearningEligibilityAndCannotBeRebound() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "attempt");
            try (final var session = fixture.open(spec)) {
                assertFalse(fixture.sources.get(session.sourceId()).eligible());
                session.bindGit(identity(run));
                assertThrows(RuntimeException.class, () -> session.bindGit(identity(run)));
                try (final var sibling = fixture.open(spec)) {
                    assertThrows(RuntimeException.class, () -> sibling.bindGit(identity(run)));
                }
                try (final var service = fixture.service()) {
                    final var handoff = service.open(run, session.id(), () -> {});
                    assertEquals(session.id(), handoff.session());
                    assertTrue(Files.exists(Path.of(handoff.socket())));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "attempt", "generation", "boot", "pid", "start", "unbound", "child"})
    void differentLaunchOrRootIsDeniedBeforeGrantOrVaultAccess(final String mutation) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "attempt");
            try (final var session = fixture.open(spec)) {
                final var exact = identity(run);
                final var wrong =
                        switch (mutation) {
                            case "run" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        "sibling-run",
                                        exact.attempt(),
                                        exact.generation(),
                                        exact.boot(),
                                        exact.pid(),
                                        exact.processStart());
                            case "attempt" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        exact.run(),
                                        "previous-attempt",
                                        exact.generation(),
                                        exact.boot(),
                                        exact.pid(),
                                        exact.processStart());
                            case "generation" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        exact.run(),
                                        exact.attempt(),
                                        exact.generation() + 1,
                                        exact.boot(),
                                        exact.pid(),
                                        exact.processStart());
                            case "boot" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        exact.run(),
                                        exact.attempt(),
                                        exact.generation(),
                                        "previous-boot",
                                        exact.pid(),
                                        exact.processStart());
                            case "pid" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        exact.run(),
                                        exact.attempt(),
                                        exact.generation(),
                                        exact.boot(),
                                        exact.pid() + 1,
                                        exact.processStart());
                            case "start" ->
                                new BestieGitSessionBinding.InvocationIdentity(
                                        exact.run(),
                                        exact.attempt(),
                                        exact.generation(),
                                        exact.boot(),
                                        exact.pid(),
                                        "previous-start");
                            default -> exact;
                        };
                if (!"unbound".equals(mutation)) {
                    session.bindGit(wrong);
                }
                if ("child".equals(mutation)) {
                    fixture.put("child-transcript-owner", session.id(), Map.of("root", "other"));
                }
                final var deniedPolicy = new BestieGitPolicy(
                        () -> {
                            throw new AssertionError("Membership must precede grants");
                        },
                        () -> {
                            throw new AssertionError("No vault access");
                        },
                        fixture.mapper);
                try (final var service = fixture.service(deniedPolicy)) {
                    assertThrows(RuntimeException.class, () -> service.open(run, session.id(), () -> {}));
                    assertFalse(Files.exists(home.resolve("git-private")));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "closed",
                "file",
                "directory",
                "owner",
                "source",
                "excluded-binding",
                "excluded-source",
                "revoked",
                "expired"
            })
    void durableMembershipChangesRevokeAlreadyIssuedAuthority(final String mutation) throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "attempt");
            final var session = fixture.open(spec);
            try {
                session.bindGit(identity(run));
                try (final var service = fixture.service()) {
                    final var handoff = service.open(run, session.id(), () -> {});
                    switch (mutation) {
                        case "closed" -> session.close();
                        case "file" -> {
                            final var path = fixture.store.path(session.id());
                            Files.move(path, path.resolveSibling("original"));
                            Files.writeString(path, "");
                        }
                        case "directory" -> {
                            final var dir = fixture.store.sessionDir(session.id());
                            Files.move(dir, dir.resolveSibling("original"));
                            Files.createSymbolicLink(dir, dir.resolveSibling("original"));
                        }
                        case "owner" -> fixture.put("task-transcript-owner", session.id(), Map.of());
                        case "source" -> fixture.put("learning-source", session.sourceId(), Map.of());
                        case "excluded-binding", "excluded-source" -> {
                            final var kind = "excluded-binding".equals(mutation)
                                    ? BestieGitSessionBinding.KIND
                                    : "learning-source";
                            final var entry = fixture.records.entries(kind).getLast();
                            fixture.records.purge(
                                    KnowledgeRecords.transaction(),
                                    fixture.records.revision(),
                                    Set.copyOf(entry.digests()));
                        }
                        case "revoked" -> fixture.put("learning-source-revocation", session.sourceId(), Map.of());
                        case "expired" -> fixture.put("learning-source-expired", session.sourceId(), Map.of());
                        default -> throw new IllegalArgumentException(mutation);
                    }
                    // A request must rejoin current membership, not rely on the asynchronous sweep.
                    assertTrue(BestieGitMembershipTest.request(handoff, "GET", "/info/refs?service=git-upload-pack")
                            .startsWith("HTTP/1.1 401"));
                    assertThrows(RuntimeException.class, () -> service.open(run, session.id(), () -> {}));
                }
            } finally {
                try {
                    session.close();
                } catch (final RuntimeException expectedCleanupFailure) {
                    // Mutated evidence cannot supply a positive closure receipt.
                }
            }
        }
    }

    private static String request(final BestieGitService.Handoff handoff, final String method, final String suffix)
            throws Exception {
        return request(handoff, handoff, URI.create(handoff.repositories().get("origin")), method, suffix);
    }

    private static String request(
            final BestieGitService.Handoff transport,
            final BestieGitService.Handoff credentials,
            final URI repository,
            final String method,
            final String suffix)
            throws Exception {
        final var auth = Base64.getEncoder()
                .encodeToString(
                        (credentials.username() + ":" + credentials.password()).getBytes(StandardCharsets.UTF_8));
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(transport.socket()));
            final var request = ByteBuffer.wrap(
                    (method + " " + repository.getPath() + suffix + " HTTP/1.1\r\nHost: " + repository.getRawAuthority()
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

    @Test
    void closureReceiptsSurviveRestartAndContinuationGetsFreshResources() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var first = fixture.run(spec, "first");
            final var next = fixture.run(spec, "next");
            final var unused = fixture.run(spec, "unused");
            try (final var session = fixture.open(spec);
                    final var continuation = fixture.open(spec);
                    final var unusedSession = fixture.open(spec);
                    final var service = fixture.service()) {
                session.bindGit(identity(first));
                continuation.bindGit(identity(next));
                unusedSession.bindGit(identity(unused));
                final var handoff = service.open(first, session.id(), () -> {});
                assertFalse(service.attemptResourcesDrained(first.attempt()));
                assertFalse(service.resourcesDrained());
                assertThrows(SecurityException.class, () -> service.open(next, continuation.id(), () -> {}));
                service.closeAttempt(first.attempt());
                awaitDrain(service, first.attempt());
                assertFalse(Files.exists(Path.of(handoff.socket())));
                try (final var restarted = fixture.service()) {
                    assertTrue(restarted.attemptResourcesDrained(first.attempt()));
                    assertThrows(SecurityException.class, () -> restarted.open(first, session.id(), () -> {}));
                }
                final var fresh = service.open(next, continuation.id(), () -> {});
                assertEquals(handoff.port(), fresh.port(), "One listener belongs to the logical run, not the attempt");
                assertEquals(continuation.id(), fresh.session());
                assertNotEquals(handoff.session(), fresh.session());
                assertNotEquals(handoff.username(), fresh.username());
                assertNotEquals(handoff.password(), fresh.password());
                assertNotEquals(handoff.socket(), fresh.socket());
                final var oldRepository = URI.create(handoff.repositories().get("origin"));
                final var newRepository = URI.create(fresh.repositories().get("origin"));
                assertNotEquals(oldRepository.getPath(), newRepository.getPath());
                assertTrue(Files.exists(Path.of(fresh.socket())));
                assertFalse(service.resourcesDrained(), "Attempt drain must not certify the still-owned listener");
                for (final var repository : List.of(oldRepository, newRepository)) {
                    assertTrue(request(fresh, handoff, repository, "GET", "/info/refs?service=git-upload-pack")
                            .startsWith("HTTP/1.1 401"));
                    assertEquals(0, fixture.credentialLookups.get(), "Retired credentials must not reach the vault");
                }
                service.closeRun(next.id());
                awaitDrain(service, next.attempt());
                assertFalse(Files.exists(Path.of(fresh.socket())));
                assertThrows(SecurityException.class, () -> service.open(next, continuation.id(), () -> {}));
                assertThrows(SecurityException.class, () -> service.open(unused, unusedSession.id(), () -> {}));
                service.fenceAll();
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (!service.resourcesDrained()) {
                        Thread.sleep(10);
                    }
                });
            }
        }
    }

    @Test
    void finalAuthorityDenialAfterRelayAllocationCanProveCleanupAcrossRestart() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "denied-handoff");
            final var endpoint = new AtomicReference<Path>();
            try (final var session = fixture.open(spec);
                    final var service = fixture.service()) {
                session.bindGit(identity(run));
                assertThrows(
                        SecurityException.class,
                        () -> service.open(run, session.id(), () -> {
                            try (final var paths = Files.list(home)) {
                                final var allocated = paths.map(path -> path.resolve("bridge"))
                                        .filter(Files::exists)
                                        .findFirst();
                                if (allocated.isPresent()) {
                                    endpoint.set(allocated.orElseThrow());
                                    throw new SecurityException("Fixture revocation before capability handoff");
                                }
                            } catch (final IOException failure) {
                                throw new UncheckedIOException(failure);
                            }
                        }));
                assertNotNull(endpoint.get(), "Denial must occur after the actual relay endpoint exists");
                awaitDrain(service, run.attempt());
                assertFalse(Files.exists(endpoint.get()));
                assertThrows(SecurityException.class, () -> service.open(run, session.id(), () -> {}));
                service.fenceAll();
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (!service.resourcesDrained()) {
                        Thread.sleep(10);
                    }
                });
                try (final var restarted = fixture.service()) {
                    assertTrue(restarted.attemptResourcesDrained(run));
                    assertTrue(restarted.resourcesDrained());
                    assertThrows(SecurityException.class, () -> restarted.open(run, session.id(), () -> {}));
                }
            }
        }
    }

    @Test
    void persistedPendingAllocationCannotBeForgottenOnRestartOrByWorkerExit() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var old = fixture.run(spec, "lost-controller-attempt");
            fixture.put(
                    BestieGitResourceReceipt.KIND,
                    old.attempt(),
                    new BestieGitResourceReceipt(1, identity(old), false));
            final var next = fixture.run(spec, "continuation");
            try (final var session = fixture.open(spec);
                    final var service = fixture.service()) {
                session.bindGit(identity(next));
                assertFalse(service.attemptResourcesDrained(old.attempt()));
                service.closeAttempt(old.attempt());
                service.closeRun(old.id());
                assertFalse(service.attemptResourcesDrained(old.attempt()));
                assertThrows(SecurityException.class, () -> service.open(next, session.id(), () -> {}));
                service.fenceAll();
                assertFalse(service.resourcesDrained());
                assertFalse(Files.exists(home.resolve("git-private")), "No replacement resources may be allocated");
            }
        }
    }

    @Test
    void relayEndpointReplacementRetainsStickyControllerCleanupDebt() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = fixture.service()) {
                session.bindGit(identity(run));
                final var handoff = service.open(run, session.id(), () -> {});
                final var endpoint = Path.of(handoff.socket());
                final var original = endpoint.resolveSibling("original");
                Files.move(endpoint, original);
                Files.writeString(endpoint, "replacement");
                service.closeAttempt(run.attempt());
                assertEquals("replacement", Files.readString(endpoint));
                assertFalse(service.attemptResourcesDrained(run.attempt()));
                Files.delete(endpoint);
                Files.move(original, endpoint);
                service.closeAttempt(run.attempt());
                assertFalse(
                        service.attemptResourcesDrained(run.attempt()), "A later close cannot erase failed cleanup");
                try (final var restarted = fixture.service()) {
                    assertFalse(restarted.attemptResourcesDrained(run.attempt()));
                }
            }
        }
    }

    @Test
    void serviceFenceSerializesWithAllocationAndCannotMissTheNewListener() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var run = fixture.run(spec, "attempt");
            try (final var session = fixture.open(spec);
                    final var service = fixture.service();
                    final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                session.bindGit(identity(run));
                final var entered = new CountDownLatch(1);
                final var release = new CountDownLatch(1);
                final var closing = new CountDownLatch(1);
                final var opening = executor.submit(() -> service.open(run, session.id(), () -> {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Fixture allocation not released");
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    final var fencing = executor.submit(() -> {
                        closing.countDown();
                        service.fenceAll();
                    });
                    assertTrue(closing.await(5, TimeUnit.SECONDS));
                    assertFalse(fencing.isDone(), "Fence must not bypass the allocation's home exclusion");
                    release.countDown();
                    final var handoff = opening.get(5, TimeUnit.SECONDS);
                    fencing.get(5, TimeUnit.SECONDS);
                    awaitDrain(service, run.attempt());
                    assertFalse(Files.exists(Path.of(handoff.socket())));
                    assertThrows(SecurityException.class, () -> service.open(run, session.id(), () -> {}));
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void serviceFenceRetiresEveryOwnerBeforeEffectReceiptFailure() throws Exception {
        try (final var fixture = new Fixture(home)) {
            final var spec = fixture.spec();
            final var first = run(spec, "first-run", "first-attempt");
            final var second = run(spec, "second-run", "second-attempt");
            try (final var firstSession = fixture.open(spec);
                    final var secondSession = fixture.open(spec);
                    final var service = fixture.service()) {
                firstSession.bindGit(identity(first));
                secondSession.bindGit(identity(second));
                final var firstHandoff = service.open(first, firstSession.id(), () -> {});
                final var secondHandoff = service.open(second, secondSession.id(), () -> {});
                final var view = fixture.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
                final var receipts = view.entries(BestieGitReadOnlyReceipt.KIND).stream()
                        .map(entry -> view.read(entry, BestieGitReadOnlyReceipt.class))
                        .toList();
                // Every effect traversal must fail, independently of owner/attempt iteration order.
                for (final var receipt : receipts) {
                    fixture.put(
                            BestieGitReadOnlyReceipt.KIND, receipt.invocation().attempt(), Map.of());
                }
                try {
                    assertThrows(RuntimeException.class, service::fenceAll);
                    awaitDrain(service, first.attempt());
                    awaitDrain(service, second.attempt());
                    assertFalse(Files.exists(Path.of(firstHandoff.socket())));
                    assertFalse(Files.exists(Path.of(secondHandoff.socket())));
                    assertThrows(SecurityException.class, () -> service.open(first, firstSession.id(), () -> {}));
                    assertThrows(SecurityException.class, () -> service.open(second, secondSession.id(), () -> {}));
                } finally {
                    for (final var receipt : receipts) {
                        fixture.put(
                                BestieGitReadOnlyReceipt.KIND,
                                receipt.invocation().attempt(),
                                receipt);
                    }
                }
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (!service.resourcesDrained()) {
                        Thread.sleep(10);
                    }
                });
            }
        }
    }

    private static void awaitDrain(final BestieGitService service, final String attempt) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (!service.attemptResourcesDrained(attempt)) {
                Thread.sleep(10);
            }
        });
    }

    private static BestieConfigurationService.Resolved resolved(
            final String upstream, final List<String> ceiling, final String revision) {
        return new BestieConfigurationService.Resolved(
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
                                                                revision,
                                                                "enabled",
                                                                true,
                                                                "alias",
                                                                "origin",
                                                                "upstream",
                                                                upstream,
                                                                "permission",
                                                                "read",
                                                                "anonymous",
                                                                true))),
                                "executionPolicies", Map.of("policy", Map.of("gitGrants", ceiling)))),
                Map.of(),
                null,
                null,
                null);
    }

    private static TaskDefinition task(final List<String> grants) {
        return new TaskDefinition(
                "fixture",
                "agent",
                List.of(),
                List.of(),
                "project",
                null,
                "read git",
                "policy",
                "build",
                Map.of(),
                new TaskDefinition.Restrictions(List.of("bash"), List.of(), List.of(), null, null, Map.of(), grants),
                "$fixture/model",
                List.of(),
                null,
                new TaskDefinition.Limits("PT5M", "PT1M", 1L, 1L, 1L, 1L, 1L, 1024L, 1024L),
                null,
                null,
                List.of(),
                null);
    }

    private static Run run(final RunSpec spec, final String attempt) {
        return run(spec, "logical-run", attempt);
    }

    private static Run run(final RunSpec spec, final String runId, final String attempt) {
        return new Run(
                runId,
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
                Instant.now().toString(),
                Instant.now().plusSeconds(10).toString(),
                Instant.now().plusSeconds(60).toString(),
                null,
                null,
                Map.of(),
                null);
    }

    private static BestieGitSessionBinding.InvocationIdentity identity(final Run run) {
        return new BestieGitSessionBinding.InvocationIdentity(
                run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
    }

    /** Test-only composition using actual task creation, owned storage and generated codecs. */
    public static final class Fixture implements AutoCloseable {
        private final Path home;
        private final ArtifactTestSupport support;
        public final JsonMapper mapper;
        public final KnowledgeRecords records;
        public final BestieJournal journal;
        public final ServiceAdmissionGate gate;
        private final LearningSources sources;
        private final BestieKnowledgeAdapter adapter;
        private final BestieKnowledgeAdapter.Snapshot bound;
        private final BestieTaskSessions sessions;
        private final FileSessionStore store;
        private final AtomicInteger credentialLookups = new AtomicInteger();

        public Fixture(final Path home) throws Exception {
            this.home = home.toRealPath();
            support = new ArtifactTestSupport(this.home);
            mapper = support.mapper();
            final var config = mapper.fromString(
                    CodingAgentConfiguration.class,
                    mapper.toString(Map.of(
                            "storageHome",
                            this.home.toString(),
                            "memory",
                            Map.of("mode", "AUTO"),
                            "skills",
                            Map.of("enabled", false))));
            journal = new BestieJournal(this.home.resolve("state/journal"));
            records = new KnowledgeRecords(journal, mapper);
            gate = new ServiceAdmissionGate(this.home, journal, mapper);
            sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            store = new FileSessionStore(config, mapper, Clock.systemUTC());
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())));
            adapter = testAdapter(knowledge, records, Clock.systemUTC(), () -> BestieKnowledgeService.Mode.OFF);
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "task-pin",
                    "project",
                    "",
                    destination,
                    Set.of(),
                    24000,
                    Instant.now());
            bound = adapter.bind(pin, this.home, "admitted", "invocation", policy, null);
            sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    mapper,
                    Clock.systemUTC(),
                    (spec, route) -> null,
                    new SecretRedactor(
                            new SecretRegistry(config, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
        }

        public BestieTaskSessions.Session open(final RunSpec spec) {
            return sessions.open(spec, bound, new ChatSettings("fixture", "model", null, null), () -> true);
        }

        public void bind(final BestieTaskSessions.Session session, final Run run) {
            session.bindGit(identity(run));
        }

        private void put(final String kind, final String id, final Object value) {
            records.commit(KnowledgeRecords.transaction(), records.revision(), kind, id, value);
        }

        private BestieGitPolicy policy() {
            return new BestieGitPolicy(
                    () -> BestieGitMembershipTest.resolved("https://127.0.0.1/repo.git", List.of("origin"), "v1"),
                    () -> {
                        credentialLookups.incrementAndGet();
                        throw new AssertionError("Anonymous fixture must not open vault");
                    },
                    mapper);
        }

        private RunSpec spec() {
            final var task = BestieGitMembershipTest.task(List.of("origin"));
            return new RunSpec(
                    "definition",
                    "t1",
                    "c1",
                    task,
                    Map.of(),
                    Map.of(BestieGitPolicy.PIN, mapper.toString(policy().select(task))),
                    List.of(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
        }

        private Run run(final RunSpec spec, final String attempt) {
            return BestieGitMembershipTest.run(spec, attempt);
        }

        private BestieGitService service() {
            return service(policy());
        }

        private BestieGitService service(final BestieGitPolicy policy) {
            return new BestieGitService(
                    home,
                    policy,
                    new SecretRegistry(null, List.of(), null, List.of()),
                    Clock.systemUTC(),
                    null,
                    records,
                    gate,
                    new BestieGitPublicationLedger(journal, mapper, Clock.systemUTC()),
                    () -> {
                        throw new AssertionError("Read must not construct publisher");
                    });
        }

        @Override
        public void close() throws IOException {
            adapter.close();
            support.close();
            // Only fixture-owned durable storage, never the relay/listener tree being asserted.
            for (final var directory : List.of(home.resolve("state"), home.resolve("sessions"))) {
                if (Files.exists(directory)) {
                    try (final var paths = Files.walk(directory)) {
                        for (final var path :
                                paths.sorted(Comparator.reverseOrder()).toList()) {
                            Files.delete(path);
                        }
                    }
                }
            }
        }
    }
}
