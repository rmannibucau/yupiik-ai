/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import io.yupiik.ia.agent.core.sandbox.TaskGitCapability;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Only disposable local Git/TLS fixtures. No provider, model, remote repository or host credential. */
class BestieEmbeddedGitJoinTest {
    @TempDir
    Path root;

    @Test
    void defaultAdmissionIsInertAndTaskSelectionRequiresOwnerCeiling() throws Exception {
        try (final var mapper = FixtureJsonMappers.forRecords(
                BestieGitPolicy.Pin.class, BestieGitPolicy.Settings.class, TaskDefinition.class)) {
            final var policy = new BestieGitPolicy(
                    () -> {
                        throw new AssertionError("No config read for no grant");
                    },
                    () -> {
                        throw new AssertionError("No vault acquisition");
                    },
                    mapper);
            assertTrue(policy.select(task(List.of())).grants().isEmpty());
            final var configured = new BestieGitPolicy(
                    () -> resolved("https://127.0.0.1/repo.git", List.of(), "v1"),
                    () -> {
                        throw new AssertionError("Anonymous grant must not resolve vault");
                    },
                    mapper);
            assertThrows(SecurityException.class, () -> configured.select(task(List.of("origin"))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieGitPolicy.Grant(
                            "v1", true, "origin", "http://127.0.0.1/repo.git", "read", true, null, null, null));
            assertThrows(
                    SecurityException.class,
                    () -> new BestieGitPolicy.Grant(
                            "v1",
                            true,
                            "origin",
                            "https://127.0.0.1/repo.git",
                            "branch-restricted-write",
                            true,
                            null,
                            null,
                            null));
        }
    }

    @Test
    void actualGitReadUsesControllerScopeAndPrivateRelayDeniesWritesThenRevokesOnIdleMetadataChange() throws Exception {
        final var home = Files.createDirectory(
                root.resolve("controller"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var tls = tls();
        final var upstream = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setHttpsConfigurator(new HttpsConfigurator(tls));
        final var calls = new AtomicInteger();
        upstream.createContext("/repo.git/info/refs", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                // A valid empty repository advertisement, sufficient for actual git ls-remote.
                assertEquals("service=git-upload-pack", exchange.getRequestURI().getRawQuery());
                assertNull(exchange.getRequestHeaders().getFirst("Authorization"));
                final var data = "001e# service=git-upload-pack\n00000000".getBytes(StandardCharsets.US_ASCII);
                exchange.getResponseHeaders().set("Content-Type", "application/x-git-upload-pack-advertisement");
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        upstream.start();
        assertEquals(0, Files.list(home).count());
        try (final var fixture = new BestieGitMembershipTest.Fixture(home)) {
            final var mapper = fixture.mapper;
            final var upstreamUrl = "https://127.0.0.1:" + upstream.getAddress().getPort() + "/repo.git";
            final var revision = new AtomicReference<>("v1");
            final var policy = new BestieGitPolicy(
                    () -> resolved(upstreamUrl, List.of("origin"), revision.get()),
                    () -> {
                        throw new AssertionError("Upstream anonymous mode is explicit");
                    },
                    mapper);
            final var task = task(List.of("origin"));
            final var spec = new RunSpec(
                    "definition",
                    "t1",
                    "c1",
                    task,
                    Map.of(),
                    Map.of(BestieGitPolicy.PIN, mapper.toString(policy.select(task))),
                    List.of(),
                    Instant.now().toString(),
                    null,
                    "agent-task",
                    null);
            final var run = run(spec, "attempt-1");
            final var live = new AtomicBoolean(true);
            final var secrets = new SecretRegistry(null, List.of(), null, List.of());
            try (final var transcript = fixture.open(spec);
                    final var continuation = fixture.open(spec);
                    final var service = new BestieGitService(
                            home,
                            policy,
                            secrets,
                            Clock.systemUTC(),
                            tls,
                            fixture.records,
                            fixture.gate,
                            new BestieGitPublicationLedger(fixture.journal, mapper, Clock.systemUTC()),
                            () -> {
                                throw new AssertionError("Read must not construct publisher");
                            })) {
                fixture.bind(transcript, run);
                final var nextRun = run(spec, "attempt-2");
                fixture.bind(continuation, nextRun);
                final var handoff = service.open(run, transcript.id(), () -> {
                    if (!live.get()) {
                        throw new SecurityException("revoked fixture attempt");
                    }
                });
                assertTrue(secrets.mandatoryValues().contains(handoff.password()));
                assertFalse(mapper.toString(spec).contains(handoff.password()));
                assertFalse(handoff.toString().contains(handoff.password()));
                assertTrue(request(handoff, "GET", "/info/refs?service=git-receive-pack")
                        .startsWith("HTTP/1.1 403"));
                assertEquals(0, calls.get());
                final var capability = new TaskGitCapability(
                        handoff.session(),
                        handoff.repositories(),
                        handoff.username(),
                        handoff.password(),
                        Path.of(handoff.socket()),
                        handoff.port(),
                        TaskGitCapability.Authority.UNQUALIFIED);
                // Actual Git client and exact generated Git-origin configuration. The namespace half
                // of this bridge is separately qualified by core's Linux sandbox fixtures.
                final var command = new ProcessBuilder(
                        "git", "ls-remote", handoff.repositories().get("origin"));
                command.directory(root.toFile());
                command.environment().clear();
                command.environment().putAll(capability.environment());
                command.environment().put("PATH", "/usr/bin:/bin");
                command.environment().put("GIT_SSL_CAINFO", certificate().toString());
                command.redirectErrorStream(true);
                final var process = command.start();
                try {
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertEquals(0, process.exitValue(), output);
                } finally {
                    process.destroyForcibly();
                }
                assertEquals(1, calls.get());
                assertTrue(request(handoff, "GET", "/info/refs?service=git-upload-pack")
                        .startsWith("HTTP/1.1 200"));
                assertEquals(2, calls.get());
                revision.set("v2");
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (Files.exists(Path.of(handoff.socket())) && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertFalse(Files.exists(Path.of(handoff.socket())), "Idle grant replacement must close bridge");
                revision.set("v1");
                assertThrows(SecurityException.class, () -> service.open(run, continuation.id(), () -> {}));
                final var next = service.open(nextRun, continuation.id(), () -> {});
                assertNotEquals(handoff.password(), next.password());
                assertNotEquals(handoff.repositories(), next.repositories());
                service.closeAttempt("attempt-2");
                assertFalse(Files.exists(Path.of(next.socket())));
            }
        } finally {
            upstream.stop(0);
        }
        try (final var files = Files.list(home)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void workerCapabilityRejectsArbitraryDestinationsAndCredentialBearingUrls() {
        final var username = "invocation";
        final var password = "a".repeat(43);
        for (final var url : List.of(
                "https://127.0.0.1:12345/git/invocation/origin.git",
                "http://localhost:12345/git/invocation/origin.git",
                "http://127.0.0.1:23456/git/invocation/origin.git",
                "http://user:pass@127.0.0.1:12345/git/invocation/origin.git")) {
            assertThrows(
                    SecurityException.class,
                    () -> new TaskGitCapability(
                            "s",
                            Map.of("origin", url),
                            username,
                            password,
                            root.resolve("git-private/bridge"),
                            12345,
                            TaskGitCapability.Authority.UNQUALIFIED));
        }
    }

    private String request(final BestieGitService.Handoff handoff, final String method, final String suffix)
            throws Exception {
        final var repository = URI.create(handoff.repositories().get("origin"));
        final var auth = Base64.getEncoder()
                .encodeToString((handoff.username() + ":" + handoff.password()).getBytes(StandardCharsets.UTF_8));
        try (final var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(handoff.socket()));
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

    private BestieConfigurationService.Resolved resolved(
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

    private TaskDefinition task(final List<String> grants) {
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

    private Run run(final RunSpec spec, final String attempt) {
        return new Run(
                "logical-run",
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

    private Path certificate() {
        return root.resolve("upstream.pem");
    }

    private SSLContext tls() throws Exception {
        final var file = root.resolve("upstream.p12");
        keytool(
                "-genkeypair",
                "-alias",
                "local",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=IP:127.0.0.1,DNS:localhost",
                "-storetype",
                "PKCS12",
                "-keystore",
                file.toString(),
                "-storepass",
                "test-password",
                "-keypass",
                "test-password",
                "-noprompt");
        keytool(
                "-exportcert",
                "-rfc",
                "-alias",
                "local",
                "-keystore",
                file.toString(),
                "-storepass",
                "test-password",
                "-file",
                certificate().toString());
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return tls;
    }

    private void keytool(final String... arguments) throws Exception {
        final var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(arguments));
        final var process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(root.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
    }
}
