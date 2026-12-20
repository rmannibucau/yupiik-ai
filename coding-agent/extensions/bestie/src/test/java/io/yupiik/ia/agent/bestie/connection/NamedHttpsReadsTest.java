/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.connection;

import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.CONTRACT;
import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Route.QUALIFIED_STATUS_V1;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.BODY_LIMIT_EXCEEDED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.CANCELLED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.FAILED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.REDIRECT_DENIED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.RESPONSE_DENIED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.SUCCEEDED;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.TIMED_OUT;
import static io.yupiik.ia.agent.bestie.connection.NamedHttpsReads.Outcome.UNKNOWN_OPERATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Binding;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Name;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.OwnerPolicy;
import io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.Selection;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NamedHttpsReadsTest {
    private static final String MARKER = "synthetic-private-marker";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void recordedDispatchRequiresDurablePendingBeforeNetworkAndDoesNotReplay(@TempDir final Path temporary)
            throws Exception {
        final var root = temporary.toRealPath();
        final var directory = root.resolve("evidence");
        final var journal = new BestieJournal(directory);
        final var evidence = new ManagedHttpsEvidence(journal);
        final var binding = new Binding("run", "attempt", 1, "process", "session");
        try (final var fixture = new Fixture()) {
            final var requests = new AtomicInteger();
            final var pendingAtRequest = new AtomicBoolean();
            fixture.server.createContext("/owner", exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    pendingAtRequest.set(new ManagedHttpsEvidence(new BestieJournal(directory))
                            .hasUnresolvedDrainage("run", "attempt", 1));
                    exchange.getResponseHeaders().set("X-Fixture", MARKER);
                    exchange.sendResponseHeaders(200, MARKER.length());
                    exchange.getResponseBody().write(MARKER.getBytes(UTF_8));
                }
            });
            final var name = new Name("monitor", "health");
            final var owner = new OwnerPolicy(
                    "owner-1", Map.of(name, fixture.operation("/owner", MARKER.length())), fixture.transport);
            final var drift = new OwnerPolicy("owner-2", owner.operations(), fixture.transport);
            final var defaults = new OwnerPolicy(owner.revision(), owner.operations());
            final var selection = new Selection(CONTRACT, Set.of(name));
            final var scope = ManagedHttpsInvocation.admit("run", selection, owner, QUALIFIED_STATUS_V1);
            final var defaultScope = ManagedHttpsInvocation.admit("run", selection, defaults, QUALIFIED_STATUS_V1);
            assertNotEquals(defaultScope.grants().get(name), scope.grants().get(name));
            final var unavailable = new ManagedHttpsEvidence(new BestieJournal(root.resolve("unavailable"), path -> {
                throw new IOException("Synthetic durability failure");
            }));
            try (final var denied = new ManagedHttpsInvocation(scope, binding);
                    final var oldDefault = new ManagedHttpsInvocation(defaultScope, binding);
                    final var allowed = new ManagedHttpsInvocation(scope, binding)) {
                assertTrue(oldDefault
                        .dispatchRecorded(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health", evidence)
                        .isEmpty());
                assertTrue(
                        allowed.dispatchRecorded(binding, defaults, QUALIFIED_STATUS_V1, "monitor", "health", evidence)
                                .isEmpty());
                assertTrue(allowed.dispatchRecorded(binding, drift, QUALIFIED_STATUS_V1, "monitor", "health", evidence)
                        .isEmpty());
                assertFalse(evidence.hasUnresolvedDrainage("run", "attempt", 1));
                assertThrows(
                        BestieJournal.JournalException.class,
                        () -> denied.dispatchRecorded(
                                binding, owner, QUALIFIED_STATUS_V1, "monitor", "health", unavailable));
                assertEquals(0, requests.get());
                assertEquals(
                        Optional.of(SUCCEEDED),
                        allowed.dispatchRecorded(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health", evidence));
                assertTrue(pendingAtRequest.get());
            }
            final var recovered = new ManagedHttpsEvidence(new BestieJournal(directory));
            assertTrue(recovered.hasUnresolvedDrainage("run", "attempt", 1));
            final var pendingRecords = journal.readEntries(ManagedHttpsEvidence.PENDING);
            final var observations = journal.readEntries(ManagedHttpsEvidence.OBSERVED);
            assertEquals(1, pendingRecords.size());
            assertEquals(1, observations.size());
            final var pending = pendingRecords.entrySet().iterator().next();
            final var observation = observations.entrySet().iterator().next();
            final var exact = new String(pending.getValue(), UTF_8);
            assertTrue(exact.matches("[0-9a-f]{64}"));
            assertEquals(pending.getKey().entityId(), observation.getKey().entityId());
            assertEquals(
                    pending.getKey().transactionId() + "\n" + exact + "\nSUCCEEDED",
                    new String(observation.getValue(), UTF_8));

            try (final var replay = new ManagedHttpsInvocation(scope, binding)) {
                assertTrue(replay.dispatchRecorded(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health", recovered)
                        .isEmpty());
            }
            assertEquals(1, requests.get());
        }
    }

    @Test
    void fencedDispatchRecordsDrainageAndCannotReplayAcrossGenerations(@TempDir final Path temporary) throws Exception {
        final var directory = temporary.toRealPath().resolve("evidence");
        final var evidence = new ManagedHttpsEvidence(new BestieJournal(directory));
        final var binding = new Binding("run", "attempt", 1, "process", "session");
        try (final var fixture = new Fixture()) {
            final var requests = new AtomicInteger();
            fixture.server.createContext("/status", exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            final var name = new Name("monitor", "health");
            final var owner =
                    new OwnerPolicy("owner-1", Map.of(name, fixture.operation("/status", 0)), fixture.transport);
            final var scope = ManagedHttpsInvocation.admit(
                    "run", new Selection(CONTRACT, Set.of(name)), owner, QUALIFIED_STATUS_V1);
            try (final var first = new ManagedHttpsInvocation(scope, binding)) {
                assertEquals(
                        Optional.of(SUCCEEDED),
                        first.dispatchFenced(binding, owner, "monitor", "health", evidence, () -> {}, () -> {}));
            }
            final var recovered = new ManagedHttpsEvidence(new BestieJournal(directory));
            assertFalse(recovered.hasUnresolvedDrainage("run", "attempt", 1));
            final var next = new Binding("run", "next-attempt", 2, "next-process", "next-session");
            try (final var replay = new ManagedHttpsInvocation(scope, next)) {
                assertTrue(replay.dispatchFenced(next, owner, "monitor", "health", recovered, () -> {}, () -> {})
                        .isEmpty());
            }

            final var fresh = new Binding("fresh-run", "attempt", 1, "process", "session");
            final var freshScope = ManagedHttpsInvocation.admit(
                    fresh.runId(), new Selection(CONTRACT, Set.of(name)), owner, QUALIFIED_STATUS_V1);
            final var releases = new AtomicInteger();
            try (final var refused = new ManagedHttpsInvocation(freshScope, fresh)) {
                assertEquals(
                        Optional.of(FAILED),
                        refused.dispatchFenced(
                                fresh,
                                owner,
                                "monitor",
                                "health",
                                evidence,
                                () -> {
                                    assertTrue(evidence.hasUnresolvedDrainage(
                                            fresh.runId(), fresh.attempt(), fresh.generation()));
                                    throw new SecurityException("Live configuration changed");
                                },
                                releases::incrementAndGet));
            }
            assertEquals(1, releases.get());
            assertFalse(recovered.hasUnresolvedDrainage(fresh.runId(), fresh.attempt(), fresh.generation()));
            assertEquals(1, requests.get());
        }
    }

    @Test
    void bridgeOnlyDispatchesTheCurrentAdmittedFixedReadOnce() throws Exception {
        try (final var fixture = new Fixture()) {
            final var requests = new AtomicInteger();
            final var observed = new AtomicReference<String>();
            fixture.server.createContext("/", exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    observed.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            final var name = new Name("monitor", "health");
            final var task = new Selection(CONTRACT, Set.of(name));
            final var owner =
                    new OwnerPolicy("owner-1", Map.of(name, fixture.operation("/owner", 0)), fixture.transport);
            final var drift =
                    new OwnerPolicy("owner-1", Map.of(name, fixture.operation("/other", 0)), fixture.transport);
            final var binding = new Binding("run", "attempt", 1, "process", "session");
            final var empty = ManagedHttpsInvocation.admit("run", null, owner, QUALIFIED_STATUS_V1);
            final var scope = ManagedHttpsInvocation.admit("run", task, owner, QUALIFIED_STATUS_V1);
            final var revoked = new ManagedHttpsInvocation(scope, binding);
            revoked.close();
            try (final var omitted = new ManagedHttpsInvocation(empty, binding);
                    final var admitted = new ManagedHttpsInvocation(scope, binding)) {
                assertTrue(omitted.dispatch(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
                assertTrue(revoked.dispatch(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
                assertTrue(admitted.dispatch(binding, drift, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
                assertEquals(0, requests.get());
                assertEquals(
                        Optional.of(SUCCEEDED),
                        admitted.dispatch(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health"));
                assertTrue(admitted.dispatch(binding, owner, QUALIFIED_STATUS_V1, "monitor", "health")
                        .isEmpty());
                assertEquals("GET /owner", observed.get());
                assertEquals(1, requests.get());
            }
        }
    }

    @Test
    void onlyResolvesExactNamesFromTheCopiedOwnerTable() throws Exception {
        try (final var fixture = new Fixture()) {
            final var requests = new AtomicInteger();
            final var observed = new AtomicReference<List<String>>();
            fixture.server.createContext("/owner/health", exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    observed.set(List.of(
                            exchange.getRequestMethod(),
                            exchange.getRequestURI().toASCIIString(),
                            String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")),
                            String.valueOf(exchange.getRequestHeaders().getFirst("Cookie")),
                            String.valueOf(exchange.getRequestBody().read())));
                    final var bytes = MARKER.getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Set-Cookie", "fixture=" + MARKER);
                    exchange.getResponseHeaders().set("X-Fixture", MARKER);
                    // Status-only reads accept all 2xx responses and never return the body.
                    exchange.sendResponseHeaders(202, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            final var operations = new HashMap<>(Map.of("health", fixture.operation("/owner/health", MARKER.length())));
            try (final var adapter = fixture.adapter(operations)) {
                operations.put("health", fixture.operation("/elsewhere", 0));
                operations.put("elsewhere", fixture.operation("/owner/health", 0));
                assertEquals(UNKNOWN_OPERATION, adapter.read(null));
                assertEquals(UNKNOWN_OPERATION, adapter.read("elsewhere"));
                assertEquals(UNKNOWN_OPERATION, adapter.read("health?target=/elsewhere"));
                assertEquals(
                        UNKNOWN_OPERATION,
                        adapter.read(fixture.uri("/owner/health").toString()));
                assertEquals(0, requests.get());
                assertEquals(SUCCEEDED, adapter.read("health"));
                assertEquals(SUCCEEDED, adapter.read("health"));
                assertEquals(List.of("GET", "/owner/health", "null", "null", "-1"), observed.get());
                assertEquals(2, requests.get());
            }
        }
    }

    @Test
    void deniesRedirectsWithoutFollowingSameOrCrossOriginLocations() throws Exception {
        try (final var source = new Fixture();
                final var other = new Fixture()) {
            final var followed = new AtomicInteger();
            for (final var fixture : List.of(source, other)) {
                fixture.server.createContext("/sink", exchange -> {
                    try (exchange) {
                        followed.incrementAndGet();
                        exchange.sendResponseHeaders(204, -1);
                    }
                });
            }
            final var operations = new HashMap<String, NamedHttpsReads.Operation>();
            for (final int status : new int[] {301, 302, 303, 304, 307, 308}) {
                final var name = "status-" + status;
                final var path = "/" + name;
                operations.put(name, source.operation(path, 0));
                source.server.createContext(path, exchange -> {
                    try (exchange) {
                        final var location =
                                switch (status) {
                                    case 301 -> "/sink";
                                    case 302 -> source.uri("/sink").toString();
                                    case 303 -> other.uri("/sink").toString();
                                    case 307 ->
                                        "//localhost:"
                                                + other.server.getAddress().getPort() + "/sink";
                                    case 308 ->
                                        "http://localhost:"
                                                + other.server.getAddress().getPort() + "/sink";
                                    default -> null;
                                };
                        if (location != null) {
                            exchange.getResponseHeaders().set("Location", location + "?private=" + MARKER);
                        }
                        exchange.sendResponseHeaders(status, -1);
                    }
                });
            }
            try (final var adapter = source.adapter(operations)) {
                for (final var name : operations.keySet()) {
                    assertEquals(REDIRECT_DENIED, adapter.read(name), name);
                }
                assertEquals(0, followed.get());
            }
        }
    }

    @Test
    void deniesRedirectEvenWhenTheBodyNeverFinishes() throws Exception {
        final var release = new CountDownLatch(1);
        try (final var fixture = new Fixture()) {
            fixture.server.createContext("/redirect", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Location", "/sink");
                    exchange.sendResponseHeaders(302, 0);
                    exchange.getResponseBody().flush();
                    release.await(8, SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            try (final var adapter = fixture.adapter(Map.of("redirect", fixture.operation("/redirect", 0)))) {
                try {
                    assertEquals(REDIRECT_DENIED, adapter.read("redirect"));
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void discardsUnsuccessfulResponsesAndRejectsOversizeChunkedSuccess() throws Exception {
        try (final var fixture = new Fixture()) {
            for (final int status : new int[] {200, 403}) {
                fixture.server.createContext("/status-" + status, exchange -> {
                    try (exchange) {
                        exchange.getResponseHeaders().set("X-Fixture", MARKER);
                        exchange.sendResponseHeaders(status, 0);
                        exchange.getResponseBody().write(MARKER.getBytes(UTF_8));
                    }
                });
            }
            try (final var adapter = fixture.adapter(Map.of(
                    "overflow", fixture.operation("/status-200", 4),
                    "forbidden", fixture.operation("/status-403", 4)))) {
                assertEquals(BODY_LIMIT_EXCEEDED, adapter.read("overflow"));
                assertEquals(RESPONSE_DENIED, adapter.read("forbidden"));
            }
        }
    }

    @Test
    void directOperationsUseTheirExplicitLimitsAboveTheDefaults() throws Exception {
        try (final var fixture = new Fixture()) {
            final var body = new byte[70_000];
            fixture.server.createContext("/large", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(body);
                }
            });
            final var target = fixture.uri("/large");
            final var timeout = Duration.ofSeconds(20);
            try (final var adapter = fixture.adapter(Map.of(
                    "fits", new NamedHttpsReads.Operation(target, timeout, body.length),
                    "overflow", new NamedHttpsReads.Operation(target, timeout, body.length - 1)))) {
                assertEquals(SUCCEEDED, adapter.read("fits"));
                assertEquals(BODY_LIMIT_EXCEEDED, adapter.read("overflow"));
            }
        }
    }

    @Test
    void deadlineAlsoBoundsAStalledSuccessBody() throws Exception {
        final var headers = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var fixture = new Fixture()) {
            fixture.stalled(headers, release);
            try (final var adapter = fixture.adapter(
                    Map.of("stall", new NamedHttpsReads.Operation(fixture.uri("/stall"), Duration.ofSeconds(2), 8)))) {
                try {
                    assertEquals(TIMED_OUT, adapter.read("stall"));
                    assertEquals(0, headers.getCount(), "server must reach the body phase");
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void interruptCancelsInFlightWaitAndPreservesInterruptFlag() throws Exception {
        final var headers = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (final var fixture = new Fixture()) {
            fixture.stalled(headers, release);
            try (final var adapter = fixture.adapter(
                    Map.of("stall", new NamedHttpsReads.Operation(fixture.uri("/stall"), Duration.ofSeconds(10), 8)))) {
                final var outcome = new AtomicReference<NamedHttpsReads.Outcome>();
                final var interrupted = new AtomicBoolean();
                final var worker = Thread.ofVirtual().start(() -> {
                    outcome.set(adapter.read("stall"));
                    interrupted.set(Thread.currentThread().isInterrupted());
                });
                try {
                    assertTrue(headers.await(5, SECONDS));
                    worker.interrupt();
                    worker.join(SECONDS.toMillis(2));
                    assertFalse(worker.isAlive());
                    assertEquals(CANCELLED, outcome.get());
                    assertTrue(interrupted.get());
                } finally {
                    release.countDown();
                    worker.interrupt();
                    worker.join(SECONDS.toMillis(2));
                }
            }
        }
    }

    @Test
    void invalidOwnerOptionsAreRejectedWithoutEcho() {
        for (final var target : List.of(
                "http://localhost/",
                "https://" + MARKER + "@localhost/",
                "https://localhost/?" + MARKER,
                "https://localhost/#" + MARKER,
                "https://localhost:65536/",
                "https://localhost/a/../health",
                "https://localhost/%2Fhealth")) {
            final var error = assertThrows(
                    IllegalArgumentException.class,
                    () -> new NamedHttpsReads.Operation(URI.create(target), TIMEOUT, 1));
            assertEquals("Invalid managed HTTPS operation configuration", error.getMessage());
        }
        final var uri = URI.create("https://localhost/health");
        assertThrows(IllegalArgumentException.class, () -> new NamedHttpsReads.Operation(uri, Duration.ZERO, 1));
        assertThrows(IllegalArgumentException.class, () -> new NamedHttpsReads.Operation(uri, TIMEOUT, -1));
        final var max = Duration.ofNanos(Long.MAX_VALUE);
        assertEquals(
                Long.MAX_VALUE,
                new NamedHttpsReads.Operation(uri, max, Integer.MAX_VALUE)
                        .timeout()
                        .toNanos());
        assertThrows(IllegalArgumentException.class, () -> new NamedHttpsReads.Operation(uri, max.plusNanos(1), 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new NamedHttpsReads.Operation(uri, Duration.ofSeconds(Long.MAX_VALUE), 1));
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpsServer server;
        private final RestrictedHttps transport;

        private Fixture() throws Exception {
            final var store = KeyStore.getInstance("PKCS12");
            final var password = "changeit".toCharArray();
            try (final var in = NamedHttpsReadsTest.class.getResourceAsStream(
                    "/io/yupiik/ia/agent/bestie/runtime/budget-provider.p12")) {
                assertNotNull(in);
                store.load(in, password);
            }
            final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            final var tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
            final var trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trusted.init(store);
            transport = RestrictedHttps.forTrustManagers(trusted.getTrustManagers());
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.start();
        }

        private void stalled(final CountDownLatch headers, final CountDownLatch release) {
            server.createContext("/stall", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    headers.countDown();
                    release.await(12, SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        private URI uri(final String path) {
            return URI.create("https://localhost:" + server.getAddress().getPort() + path);
        }

        private NamedHttpsReads.Operation operation(final String path, final int bytes) {
            return new NamedHttpsReads.Operation(uri(path), TIMEOUT, bytes);
        }

        private NamedHttpsReads adapter(final Map<String, NamedHttpsReads.Operation> operations) {
            return new NamedHttpsReads(operations, transport);
        }

        @Override
        public void close() {
            try (transport) {
                server.stop(0);
            }
        }
    }
}
