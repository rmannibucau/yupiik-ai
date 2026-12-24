/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real home-gate leases in a separate JVM; no host service, provider or upstream requests. */
@Timeout(120)
class BestieGitDrainShutdownTest {
    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authenticatedDrainAllowsRepeatedLocalCloseWhileExternalLeaseStaysHeld(final boolean allocated)
            throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            final var run = run(spec(fixture), "attempt");
            try (final var session = fixture.open(run.spec())) {
                if (allocated) {
                    fixture.bind(session, run);
                    service.open(run, session.id(), () -> {});
                    assertFalse(service.resourcesDrained());
                }
                try (final var control = new ServiceControlServer(
                        fixture.gate,
                        () -> {
                            service.fenceAll();
                            // Join fixture-owned asynchronous handlers OUTSIDE the server's receipt lease.
                            try {
                                awaitResources(service);
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        },
                        service::resourcesDrained)) {
                    control.start("git-shutdown-test");
                    assertFalse(fixture.gate.state().fenced());
                    try (final var peer = new Peer(home, true)) {
                        final var receipt = fixture.gate.state();
                        assertTrue(receipt.fenced());
                        assertTrue(receipt.closed());
                        assertFalse(receipt.request().isEmpty());
                        try (final var closing = new Closing(service)) {
                            assertTrue(closing.done.await(30, TimeUnit.SECONDS), closing::stack);
                            assertNull(closing.failure.get());
                        }
                        try (final var closing = new Closing(service)) {
                            assertTrue(closing.done.await(30, TimeUnit.SECONDS), closing::stack);
                            assertNull(closing.failure.get());
                        }
                        peer.verify(); // Validates the exact receipt and still-held OS lease after BOTH closes.
                        assertEquals(receipt, fixture.gate.state(), "Local teardown cannot revise the fence");
                    }
                    assertThrows(RuntimeException.class, () -> service.open(run, session.id(), () -> {}));
                }
            }
        }
    }

    @Test
    void activeCloseStillWaitsForExternalGate() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            assertTrue(service.resourcesDrained(), "An inert service is empty, but has not been fenced");
            try (final var peer = new Peer(home, false);
                    final var closing = new Closing(service)) {
                assertGateWait(closing);
                peer.verify();
            }
            closeNow(service); // Interrupted acquisition is retryable; admissions were never waived.
            assertTrue(service.resourcesDrained());
        }
    }

    @Test
    void failedRelayCleanupCannotUseClosedFlagAsDrainProof() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            final var run = run(spec(fixture), "attempt");
            try (final var session = fixture.open(run.spec())) {
                fixture.bind(session, run);
                final var endpoint =
                        Path.of(service.open(run, session.id(), () -> {}).socket());
                final var original = endpoint.resolveSibling("original");
                Files.move(endpoint, original);
                Files.writeString(endpoint, "replacement");
                service.fenceAll();
                assertFalse(service.resourcesDrained());
                assertFalse(service.attemptEffectsResolved(run));
                try (final var peer = new Peer(home, false);
                        final var closing = new Closing(service)) {
                    assertGateWait(closing);
                    peer.verify();
                }
                assertEquals("replacement", Files.readString(endpoint));
                Files.delete(endpoint);
                Files.move(original, endpoint);
                closeNow(service);
                assertFalse(service.resourcesDrained(), "Restoration cannot erase sticky cleanup failure");
                assertFalse(service.attemptEffectsResolved(run));
                assertThrows(SecurityException.class, () -> service.open(run, session.id(), () -> {}));
            }
        }
    }

    @Test
    void failedEffectPersistenceCannotEnableLocalCloseButCanRetryUnderGate() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            final var run = run(spec(fixture), "attempt");
            try (final var session = fixture.open(run.spec())) {
                fixture.bind(session, run);
                service.open(run, session.id(), () -> {});
                final var entry =
                        fixture.records.entries(BestieGitReadOnlyReceipt.KIND).getLast();
                final var receipt = fixture.records.read(entry, BestieGitReadOnlyReceipt.class);
                put(fixture, BestieGitReadOnlyReceipt.KIND, run.attempt(), Map.of());
                try {
                    assertThrows(RuntimeException.class, service::fenceAll);
                    // Even positive resource proof must not mask a failed effect traversal.
                    awaitResources(service);
                    try (final var peer = new Peer(home, false);
                            final var closing = new Closing(service)) {
                        assertGateWait(closing);
                        peer.verify();
                    }
                } finally {
                    put(fixture, BestieGitReadOnlyReceipt.KIND, run.attempt(), receipt);
                }
                closeNow(service);
                awaitResources(service);
                assertTrue(service.attemptEffectsResolved(run));
            }
        }
    }

    @Test
    void lostResourceDebtCannotEnableLocalClose() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            service.fenceAll();
            assertTrue(service.resourcesDrained());
            final var run = run(spec(fixture), "lost-attempt");
            put(
                    fixture,
                    BestieGitResourceReceipt.KIND,
                    run.attempt(),
                    new BestieGitResourceReceipt(
                            1,
                            new BestieGitSessionBinding.InvocationIdentity(
                                    run.id(),
                                    run.attempt(),
                                    run.generation(),
                                    run.boot(),
                                    run.pid(),
                                    run.processStart()),
                            false));
            assertFalse(service.resourcesDrained());
            try (final var peer = new Peer(home, false);
                    final var closing = new Closing(service)) {
                assertGateWait(closing);
                peer.verify();
            }
            assertFalse(service.attemptResourcesDrained(run));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lostOrPurgedEffectDebtCannotEnableLocalCloseDespiteResourceProof(final boolean purged) throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            service.fenceAll();
            assertTrue(service.resourcesDrained());
            final var run = run(spec(fixture), "lost-attempt");
            final var identity = new BestieGitSessionBinding.InvocationIdentity(
                    run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
            put(fixture, BestieGitResourceReceipt.KIND, run.attempt(), new BestieGitResourceReceipt(1, identity, true));
            put(
                    fixture,
                    BestieGitReadOnlyReceipt.KIND,
                    run.attempt(),
                    new BestieGitReadOnlyReceipt(
                            1, identity, "session", "selection", "scope", BestieGitReadOnlyReceipt.State.PENDING));
            if (purged) {
                final var entry =
                        fixture.records.entries(BestieGitReadOnlyReceipt.KIND).getLast();
                fixture.journal.purge(
                        KnowledgeRecords.transaction(), fixture.records.revision(), Set.copyOf(entry.digests()));
            }
            assertTrue(service.resourcesDrained(), "Resource closure is not effect resolution");
            try (final var peer = new Peer(home, false);
                    final var closing = new Closing(service)) {
                assertGateWait(closing);
                peer.verify();
            }
            assertTrue(service.resourcesDrained());
        }
    }

    @Test
    void drainedResourceWithoutEffectReceiptCannotEnableLocalCloseUnderAuthenticatedLease() throws Exception {
        try (final var fixture = new BestieGitMembershipTest.Fixture(home);
                final var service = service(fixture)) {
            final var run = run(spec(fixture), "resource-only-attempt");
            final var identity = new BestieGitSessionBinding.InvocationIdentity(
                    run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
            put(fixture, BestieGitResourceReceipt.KIND, run.attempt(), new BestieGitResourceReceipt(1, identity, true));
            final var resources = fixture.records.entries(BestieGitResourceReceipt.KIND);
            assertTrue(fixture.records.entries(BestieGitReadOnlyReceipt.KIND).isEmpty());
            assertTrue(service.attemptResourcesDrained(run));
            assertFalse(service.attemptEffectsResolved(run), "Resource-only history is not effect proof");
            try (final var control =
                    new ServiceControlServer(fixture.gate, service::fenceAll, service::resourcesDrained)) {
                control.start("git-resource-only-shutdown-test");
                assertFalse(fixture.gate.state().fenced());
                try (final var peer = new Peer(home, true)) {
                    final var receipt = fixture.gate.state();
                    assertTrue(receipt.fenced());
                    assertTrue(receipt.closed());
                    assertFalse(receipt.request().isEmpty());
                    try (final var closing = new Closing(service)) {
                        assertGateWait(closing);
                        peer.verify();
                    }
                    peer.verify(); // The interrupted closer cannot release or revise the authenticated lease.
                    assertEquals(receipt, fixture.gate.state());
                }
                assertTrue(service.resourcesDrained(), "Drained resources still cannot certify absent effects");
                assertFalse(service.attemptEffectsResolved(run));
                closeNow(service);
                assertFalse(service.attemptEffectsResolved(run), "A gated retry cannot clear absent effect debt");
                assertEquals(resources, fixture.records.entries(BestieGitResourceReceipt.KIND));
                assertTrue(
                        fixture.records.entries(BestieGitReadOnlyReceipt.KIND).isEmpty());
            }
        }
    }

    private static void closeNow(final BestieGitService service) {
        service.close();
    }

    private static void put(
            final BestieGitMembershipTest.Fixture fixture, final String kind, final String id, final Object value) {
        fixture.records.commit(KnowledgeRecords.transaction(), fixture.records.revision(), kind, id, value);
    }

    private static void awaitResources(final BestieGitService service) throws InterruptedException {
        final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!service.resourcesDrained() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(service.resourcesDrained());
    }

    private static void assertGateWait(final Closing closing) throws InterruptedException {
        final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && closing.done.getCount() != 0) {
            final var stack = closing.thread.getStackTrace();
            if (Arrays.stream(stack)
                            .anyMatch(frame -> frame.getClassName().equals(ServiceAdmissionGate.class.getName())
                                    && frame.getMethodName().equals("acquire"))
                    && Arrays.stream(stack)
                            .anyMatch(frame -> frame.getClassName().equals(BestieGitService.class.getName())
                                    && frame.getMethodName().equals("fenceAll"))
                    && Arrays.stream(stack)
                            .anyMatch(frame -> frame.getMethodName().equals("acquire")
                                    && frame.getClassName().endsWith(".StorageLocks"))) {
                System.out.println("OWNED_GATE_WAIT\n" + closing.stack());
                assertEquals(1, closing.done.getCount(), "Close must remain pending under the peer lease");
                return;
            }
            Thread.sleep(10);
        }
        fail("Expected Git teardown blocked in the actual file gate:\n" + closing.stack());
    }

    private static final class Closing implements AutoCloseable {
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        private Closing(final BestieGitService service) {
            thread = Thread.ofPlatform().name("owned-git-close").start(() -> {
                try {
                    closeNow(service);
                } catch (final RuntimeException | Error error) {
                    failure.set(error);
                } finally {
                    done.countDown();
                }
            });
        }

        private String stack() {
            return Arrays.toString(thread.getStackTrace());
        }

        @Override
        public void close() {
            thread.interrupt(); // Interrupt only this fixture's waiter, never release the peer lease to
            // pass.
            try {
                assertTrue(done.await(30, TimeUnit.SECONDS), this::stack);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }

    private static final class Peer implements AutoCloseable {
        private final Process process;
        private final BufferedReader output;
        private final PrintWriter input;

        private Peer(final Path home, final boolean drain) throws Exception {
            process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin/java").toString(),
                            "-XX:TieredStopAtLevel=1",
                            "-XX:ActiveProcessorCount=2",
                            "-XX:-UsePerfData",
                            "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                            "-cp",
                            System.getProperty("java.class.path"),
                            LeasePeer.class.getName(),
                            home.toString(),
                            Boolean.toString(drain))
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            input = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8);
            try {
                expect("HELD");
            } catch (final Exception | Error failure) {
                try {
                    close();
                } catch (final Exception | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private void verify() throws Exception {
            input.println("verify");
            expect("VERIFIED");
            assertTrue(process.isAlive());
        }

        private void expect(final String line) throws Exception {
            final var result = new AtomicReference<String>();
            final var error = new AtomicReference<IOException>();
            final var reader = Thread.ofPlatform().start(() -> {
                try {
                    result.set(output.readLine());
                } catch (final IOException failure) {
                    error.set(failure);
                }
            });
            reader.join(30000);
            if (reader.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                reader.join(30000);
                fail("Owned gate peer did not respond");
            }
            if (error.get() != null) {
                throw error.get();
            }
            assertPeerResponse(line, result.get());
        }

        @Override
        public void close() throws IOException {
            input.println("exit");
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                    fail("Owned gate peer did not exit");
                }
                assertEquals(0, process.exitValue());
            } catch (final InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            } finally {
                input.close();
                output.close();
            }
        }
    }

    private static void assertPeerResponse(final String expected, final String actual) {
        assertTrue(expected.equals(actual), "Owned gate peer response mismatch");
    }

    @Test
    void peerMismatchDoesNotExposeChildResponse() {
        final var response = "PRIVATE_CHILD_RESPONSE\ncredential=PRIVATE_TOKEN";
        final var failure = assertThrows(AssertionError.class, () -> assertPeerResponse("HELD", response));
        assertTrue(failure.getMessage().startsWith("Owned gate peer response mismatch"));
        assertFalse(failure.getMessage().contains("PRIVATE_CHILD_RESPONSE"));
        assertFalse(failure.getMessage().contains("credential="));
        assertPeerResponse("HELD", "HELD");
    }

    /** Test-only child entry point; a genuine authenticated client retains its lease until fixture cleanup. */
    public static final class LeasePeer {
        public static void main(final String[] args) throws Exception {
            final var home = Path.of(args[0]);
            // Gate and foreground-owner receipts use scalar maps only, not application codecs.
            try (final var mapper = TestJsonMappers.forModels(key -> Optional.empty(), Object.class)) {
                final var gate =
                        new ServiceAdmissionGate(home, new BestieJournal(home.resolve("state/journal")), mapper);
                if (Boolean.parseBoolean(args[1])) {
                    final var client = new ServiceControlClient(gate);
                    if (!client.observe().ready()) {
                        throw new IllegalStateException("Fixture must begin with authenticated live open state");
                    }
                    try (final var lease = client.stopAdmissionsAndDrain(home)) {
                        lease.currentEvidence();
                        hold(() -> {
                            lease.currentEvidence();
                        });
                    }
                } else {
                    try (final var lease = gate.exclusive()) {
                        lease.verify();
                        hold(lease::verify);
                    }
                }
            }
        }

        private static void hold(final Check check) throws IOException {
            System.out.println("HELD");
            System.out.flush();
            final var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            while ("verify".equals(input.readLine())) {
                check.run();
                System.out.println("VERIFIED");
                System.out.flush();
            }
        }

        @FunctionalInterface
        private interface Check {
            void run() throws IOException;
        }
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
                    throw new AssertionError("No publication");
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
                                        "executionPolicies",
                                        Map.of("policy", Map.of("gitGrants", List.of("origin"))))),
                        Map.of(),
                        null,
                        null,
                        null),
                () -> {
                    throw new AssertionError("No vault");
                },
                fixture.mapper);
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
                        fixture.mapper.toString(new BestieGitPolicy.Pin(Map.of(
                                "origin",
                                new BestieGitPolicy.Selected(
                                        new BestieGitPolicy.Grant(
                                                "v1",
                                                true,
                                                "origin",
                                                "https://127.0.0.1/repo.git",
                                                "read",
                                                true,
                                                null,
                                                null,
                                                null),
                                        null))))),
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
}
