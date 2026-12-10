/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.GitReceiverAdvertisement;
import io.yupiik.ia.agent.gitproxy.Gits;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic credentials and disposable native HTTPS receiver only; never activates a live Git grant. */
@Timeout(60)
class BestieGitMediatedServiceTest {
    private static final String REF = "refs/heads/topic";
    private static final String AUTH = "Bearer synthetic-controller-only";
    private static final Path GIT = Gits.resolve(System.getenv("PATH"));

    @TempDir
    Path home;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void joinsSelectedAdvertisementRebuiltPublicationAndIndependentEffectProof(final boolean hidePostState)
            throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.owner.open(fixture.spec);
                final var service = fixture.service();
                final var client = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            fixture.owner.bind(session, fixture.run);
            final var handoff = service.open(fixture.run, session.id(), () -> {});
            assertEquals("MEDIATED_GIT_PUBLICATION", handoff.mediation());
            assertFalse(handoff.toString().contains(AUTH));
            assertFalse(fixture.owner.mapper.toString(fixture.spec).contains(AUTH));
            assertNotEquals(AUTH, handoff.password());
            assertFalse(service.attemptEffectsResolved(fixture.run));
            final var ad = fixture.request(client, handoff, "GET", "/info/refs?service=git-receive-pack", new byte[0]);
            assertEquals(200, ad.statusCode());
            final var parsed = GitReceiverAdvertisement.parse(ad.body());
            parsed.requireHead(REF, fixture.base);
            assertThrows(IOException.class, () -> parsed.head("refs/heads/private-other"));
            assertFalse(new String(ad.body(), US_ASCII).contains(fixture.other));
            assertEquals(0, fixture.posts.get());
            assertEquals(0, fixture.fetches.get());
            fixture.hideAfterPush.set(hidePostState);
            final var response = fixture.request(client, handoff, "POST", "/git-receive-pack", fixture.upload);
            assertEquals(hidePostState ? 502 : 200, response.statusCode());
            assertEquals(1, fixture.posts.get());
            assertFalse(Arrays.equals(fixture.upload, fixture.received), "Worker pack must never be forwarded raw");
            assertEquals(fixture.candidate, fixture.head());
            final var publication = fixture.ledger
                    .inspect(fixture.run.id())
                    .publications()
                    .values()
                    .iterator()
                    .next();
            assertEquals(
                    hidePostState
                            ? BestieGitPublicationLedger.State.UNCERTAIN
                            : BestieGitPublicationLedger.State.CONFIRMED,
                    publication.state());
            assertFalse(service.attemptEffectsResolved(fixture.run), "Even confirmed writes still owe resource drains");
            service.closeInvocation(fixture.run, session.id());
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (!service.attemptResourcesDrained(fixture.run)) {
                    Thread.yield();
                }
            });
            assertEquals(!hidePostState, service.attemptEffectsResolved(fixture.run));
            final var view = fixture.owner.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
            final var receipt =
                    view.read(view.entries(BestieGitReadOnlyReceipt.KIND).getLast(), BestieGitReadOnlyReceipt.class);
            assertEquals(
                    BestieGitReadOnlyReceipt.State.PENDING, receipt.state(), "Write scope never certifies read-only");
            try (final var restarted = fixture.service()) {
                assertTrue(restarted.attemptResourcesDrained(fixture.run));
                assertEquals(!hidePostState, restarted.attemptEffectsResolved(fixture.run));
            }
            if (hidePostState) {
                final var next =
                        fixture.run("attempt-2", fixture.clock.instant().plusSeconds(60));
                try (final var continuation = fixture.owner.open(fixture.spec)) {
                    fixture.owner.bind(continuation, next);
                    assertThrows(SecurityException.class, () -> service.open(next, continuation.id(), () -> {}));
                    assertEquals(1, fixture.posts.get(), "Uncertain effects block a fresh invocation");
                }
            }
            if (!hidePostState) {
                assertTrue(fixture.fetches.get() >= 2, "Authenticated base and post-state are independently fetched");
                // A new invocation cannot obtain a fresh logical-run publication allowance.
                final var next =
                        fixture.run("attempt-2", fixture.clock.instant().plusSeconds(60));
                try (final var continuation = fixture.owner.open(fixture.spec)) {
                    fixture.owner.bind(continuation, next);
                    final var fresh = service.open(next, continuation.id(), () -> {});
                    assertNotEquals(handoff.password(), fresh.password());
                    assertEquals(
                            200,
                            fixture.request(client, fresh, "GET", "/info/refs?service=git-receive-pack", new byte[0])
                                    .statusCode());
                    assertNotEquals(
                            200,
                            fixture.request(client, fresh, "POST", "/git-receive-pack", fixture.nextUpload)
                                    .statusCode());
                    assertEquals(1, fixture.posts.get());
                    assertEquals(
                            1, fixture.ledger.inspect(next.id()).publications().size());
                }
            }
        }
    }

    @Test
    void substitutedReadOnlyCertificateCannotResolveAnActualWriteScopeLiveOrAfterRestart() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.owner.open(fixture.spec);
                final var service = fixture.service()) {
            fixture.owner.bind(session, fixture.run);
            service.open(fixture.run, session.id(), () -> {});
            service.closeInvocation(fixture.run, session.id());
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (!service.attemptEffectsResolved(fixture.run)) {
                    Thread.yield();
                }
            });
            final var view = fixture.owner.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND));
            final var receipt =
                    view.read(view.entries(BestieGitReadOnlyReceipt.KIND).getLast(), BestieGitReadOnlyReceipt.class);
            fixture.owner.records.commit(
                    KnowledgeRecords.transaction(),
                    fixture.owner.records.revision(),
                    BestieGitReadOnlyReceipt.KIND,
                    fixture.run.attempt(),
                    new BestieGitReadOnlyReceipt(
                            1,
                            receipt.invocation(),
                            receipt.session(),
                            receipt.selectionFingerprint(),
                            receipt.scopeUsername(),
                            BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY));
            assertTrue(service.attemptResourcesDrained(fixture.run));
            assertFalse(service.attemptEffectsResolved(fixture.run));
            try (final var restarted = fixture.service()) {
                assertFalse(restarted.attemptEffectsResolved(fixture.run));
            }
            assertNull(fixture.ledger.inspect(fixture.run.id()));
        }
    }

    @Test
    void exactInvocationDeadlineAndCallerOwnedUriCredentialBindingNeverBecomeFreshWholeRunAuthority() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.owner.open(fixture.spec);
                final var service = fixture.service();
                final var client = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            fixture.owner.bind(session, fixture.run);
            final var handoff = service.open(fixture.run, session.id(), () -> {});
            final var upstream = URI.create(fixture.upstream);
            assertEquals(AUTH, fixture.policy.authorization(fixture.spec, "origin", upstream));
            assertThrows(SecurityException.class, () -> fixture.policy.authorization(fixture.spec, "other", upstream));
            assertThrows(
                    SecurityException.class,
                    () -> fixture.policy.authorization(
                            fixture.spec, "origin", URI.create(fixture.upstream + "/other")));
            // No advertisement means no authenticated expected-old binding and no publication.
            assertEquals(
                    502,
                    fixture.request(client, handoff, "POST", "/git-receive-pack", fixture.upload)
                            .statusCode());
            assertEquals(0, fixture.posts.get());
            fixture.clock.now = Instant.parse(fixture.run.invocationDeadline());
            assertNotEquals(
                    200,
                    fixture.request(client, handoff, "GET", "/info/refs?service=git-receive-pack", new byte[0])
                            .statusCode());
            assertThrows(SecurityException.class, () -> service.open(fixture.run, session.id(), () -> {}));
            assertEquals(0, fixture.posts.get());
            assertNull(fixture.ledger.inspect(fixture.run.id()));
        }
    }

    @Test
    void revocationDuringReceiveAdvertisementIsRecheckedBeforeReturningOrPublishing() throws Exception {
        try (final var fixture = new Fixture();
                final var session = fixture.owner.open(fixture.spec);
                final var service = fixture.service();
                final var client = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            fixture.owner.bind(session, fixture.run);
            final var revoked = new AtomicBoolean();
            final var denials = new AtomicInteger();
            final var handoff = service.open(fixture.run, session.id(), () -> {
                if (revoked.get()) {
                    denials.incrementAndGet();
                    throw new SecurityException("Synthetic invocation revoked");
                }
            });
            // Revoke only after the receive path has authorized and dispatched its upstream request.
            fixture.onAdvertisement = () -> revoked.set(true);
            try {
                final var response =
                        fixture.request(client, handoff, "GET", "/info/refs?service=git-receive-pack", new byte[0]);
                assertNotEquals(200, response.statusCode());
            } catch (final IOException cancelled) {
                // Scope revocation can close the active HTTP exchange instead of returning an error response.
            }
            assertTrue(revoked.get(), "The authenticated upstream advertisement must have been reached");
            assertTrue(denials.get() > 0, "The same operation must recheck live invocation authority");
            assertNotEquals(
                    200,
                    fixture.request(client, handoff, "POST", "/git-receive-pack", fixture.upload)
                            .statusCode());
            assertEquals(0, fixture.posts.get());
            assertEquals(0, fixture.fetches.get());
            assertNull(fixture.ledger.inspect(fixture.run.id()));
            assertEquals(fixture.base, fixture.head());
        }
    }

    private final class Fixture implements AutoCloseable {
        private final BestieGitMembershipTest.Fixture owner;
        private final MutableClock clock = new MutableClock();
        private final Pkcs12Vault vault;
        private final BestieGitPolicy policy;
        private final BestieGitPublicationLedger ledger;
        private final HttpsServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final SSLContext tls;
        private final Path repository;
        private final Path scratch;
        private final String base;
        private final String candidate;
        private final String other;
        private final byte[] upload;
        private final byte[] nextUpload;
        private final String upstream;
        private final RunSpec spec;
        private final Run run;
        private final AtomicInteger posts = new AtomicInteger();
        private final AtomicInteger fetches = new AtomicInteger();
        private final AtomicBoolean hideAfterPush = new AtomicBoolean();
        private volatile Runnable onAdvertisement = () -> {};
        private volatile byte[] received;

        private Fixture() throws Exception {
            owner = new BestieGitMembershipTest.Fixture(home);
            repository = directory("remote");
            scratch = directory("scratch");
            git(new byte[0], "init", "--bare", "--template=", repository.toString());
            git(new byte[0], "config", "pack.window", "0");
            git(new byte[0], "config", "pack.depth", "0");
            final var tree = text(git(new byte[0], "mktree"));
            base = text(git("base\n".getBytes(US_ASCII), "commit-tree", tree));
            candidate = text(git("candidate\n".getBytes(US_ASCII), "commit-tree", tree, "-p", base));
            other = text(git("private\n".getBytes(US_ASCII), "commit-tree", tree, "-p", candidate));
            git(new byte[0], "update-ref", REF, base);
            git(new byte[0], "update-ref", "refs/heads/private-other", other);
            upload = upload(base, candidate);
            nextUpload = upload(candidate, other);
            tls = tls();
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.setExecutor(executor);
            server.createContext("/repository.git/", exchange -> {
                try (exchange) {
                    if (!AUTH.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    if (hideAfterPush.get() && posts.get() > 0) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    final var path = exchange.getRequestURI().getPath();
                    final byte[] response;
                    final String type;
                    if (path.endsWith("/info/refs")) {
                        final var ad = new ByteArrayOutputStream();
                        ad.writeBytes("001f# service=git-receive-pack\n0000".getBytes(US_ASCII));
                        ad.writeBytes(git(
                                new byte[0],
                                "receive-pack",
                                "--stateless-rpc",
                                "--advertise-refs",
                                repository.toString()));
                        response = ad.toByteArray();
                        type = "application/x-git-receive-pack-advertisement";
                        onAdvertisement.run();
                    } else if (path.endsWith("/git-upload-pack")) {
                        fetches.incrementAndGet();
                        response = git(
                                exchange.getRequestBody().readNBytes(65536),
                                "upload-pack",
                                "--stateless-rpc",
                                repository.toString());
                        type = "application/x-git-upload-pack-result";
                    } else if (path.endsWith("/git-receive-pack")) {
                        posts.incrementAndGet();
                        received = exchange.getRequestBody().readNBytes(1024 * 1024);
                        response = git(received, "receive-pack", "--stateless-rpc", repository.toString());
                        type = "application/x-git-receive-pack-result";
                    } else {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type", type);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (final Exception failure) {
                    throw new IOException("Disposable native Git receiver failed", failure);
                }
            });
            server.start();
            upstream = "https://localhost:" + server.getAddress().getPort() + "/repository.git";
            vault = new Pkcs12Vault(
                    directory("vault"),
                    (policy, purpose) -> CompletableFuture.completedFuture("synthetic-password".toCharArray()),
                    new VaultUnlock.Policy(true),
                    () -> {});
            vault.management()
                    .put(
                            "GIT_AUTH",
                            AUTH.toCharArray(),
                            vault.management().list().revision());
            final var publication = new BestieGitPolicy.Publication(
                    REF, List.of("src/"), 1, clock.instant().plusSeconds(300).toString(), "QUALIFIED_GIT_EXPECTED_OLD");
            final var grant = new BestieGitPolicy.Grant(
                    "v1",
                    true,
                    "origin",
                    upstream,
                    "mediated-publication",
                    false,
                    "GIT_AUTH",
                    "authorization-header",
                    publication);
            final Map<String, Object> settings = Map.of(
                    "bestie",
                    Map.of(
                            "git",
                            new BestieGitPolicy.Settings(true, Map.of("origin", grant)),
                            "executionPolicies",
                            Map.of("policy", Map.of("gitGrants", List.of("origin")))));
            @SuppressWarnings("unchecked")
            final var document =
                    (Map<String, Object>) owner.mapper.fromString(Object.class, owner.mapper.toString(settings));
            policy = new BestieGitPolicy(
                    () -> new BestieConfigurationService.Resolved(document, Map.of(), null, null, null),
                    () -> vault,
                    owner.mapper);
            final var task = owner.mapper.fromString(TaskDefinition.class, """
                {"name":"fixture","agent":"agent","project":"project","prompt":"synthetic publication",
                 "executionPolicy":"policy","mode":"build","modelRef":"$fixture/model",
                 "restrictions":{"tools":["bash"],"gitGrants":["origin"]},
                 "limits":{"maxDuration":"PT5M","maxInvocationDuration":"PT1M","maxModelRoundsPerInvocation":1,
                   "maxRequests":1,"maxInputTokens":1,"maxOutputTokens":1,"maxToolCalls":1,
                   "maxResultBytes":1024,"maxArtifactBytes":1024}}
                """);
            spec = new RunSpec(
                    "definition",
                    "t1",
                    "c1",
                    task,
                    Map.of(),
                    Map.of(BestieGitPolicy.PIN, owner.mapper.toString(policy.select(task))),
                    List.of(),
                    clock.instant().toString(),
                    null,
                    "agent-task",
                    null);
            run = run("attempt-1", clock.instant().plusSeconds(60));
            ledger = new BestieGitPublicationLedger(owner.journal, owner.mapper, clock);
        }

        private Run run(final String attempt, final Instant deadline) {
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
                    clock.instant().toString(),
                    clock.instant().plusSeconds(10).toString(),
                    deadline.toString(),
                    null,
                    null,
                    Map.of(),
                    null);
        }

        private BestieGitService service() {
            return new BestieGitService(
                    home,
                    policy,
                    new SecretRegistry(null, List.of(), null, List.of()),
                    clock,
                    tls,
                    owner.records,
                    owner.gate,
                    ledger,
                    () -> new BestieGitPublisher(
                            ledger,
                            () -> owner.journal.snapshot().revision(),
                            scratch,
                            new GitPackNativeIndex(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                            new GitOutboundPack(GIT, Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                            tls));
        }

        private HttpResponse<byte[]> request(
                final HttpClient client,
                final BestieGitService.Handoff handoff,
                final String method,
                final String suffix,
                final byte[] body)
                throws Exception {
            final var auth = Base64.getEncoder()
                    .encodeToString((handoff.username() + ':' + handoff.password()).getBytes(US_ASCII));
            final var request = HttpRequest.newBuilder(
                            URI.create(handoff.repositories().get("origin") + suffix))
                    .timeout(Duration.ofSeconds(40))
                    .header("Authorization", "Basic " + auth);
            if ("GET".equals(method)) {
                request.GET();
            } else {
                request.header("Content-Type", "application/x-git-receive-pack-request")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        private byte[] upload(final String old, final String next) throws Exception {
            final var bytes = new ByteArrayOutputStream();
            final var payload = (old + ' ' + next + ' ' + REF + "\0report-status").getBytes(US_ASCII);
            bytes.writeBytes(
                    String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
            bytes.writeBytes(payload);
            bytes.writeBytes("0000".getBytes(US_ASCII));
            bytes.writeBytes(git(
                    (next + '\n').getBytes(US_ASCII), "pack-objects", "--stdout", "--revs", "--window=0", "--depth=0"));
            return bytes.toByteArray();
        }

        private String head() throws Exception {
            return text(git(new byte[0], "rev-parse", REF));
        }

        private byte[] git(final byte[] input, final String... arguments) throws Exception {
            final var command = new ArrayList<>(List.of(GIT.toString(), "--git-dir=" + repository));
            command.addAll(List.of(arguments));
            final var builder = new ProcessBuilder(command).directory(home.toFile());
            builder.environment().clear();
            builder.environment()
                    .putAll(Map.of(
                            "HOME",
                            "/nonexistent",
                            "GIT_CONFIG_NOSYSTEM",
                            "1",
                            "GIT_CONFIG_GLOBAL",
                            "/dev/null",
                            "GIT_AUTHOR_NAME",
                            "Test",
                            "GIT_AUTHOR_EMAIL",
                            "test@example.invalid",
                            "GIT_COMMITTER_NAME",
                            "Test",
                            "GIT_COMMITTER_EMAIL",
                            "test@example.invalid"));
            final var process = builder.start();
            final var stdout = new FutureTask<>(() -> process.getInputStream().readNBytes(2 * 1024 * 1024));
            final var stderr = new FutureTask<>(() -> process.getErrorStream().readNBytes(4096));
            final var out = Thread.ofVirtual().start(stdout);
            final var err = Thread.ofVirtual().start(stderr);
            try {
                try (final var stream = process.getOutputStream()) {
                    stream.write(input);
                }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), new String(stderr.get(5, TimeUnit.SECONDS), US_ASCII));
                return stdout.get(5, TimeUnit.SECONDS);
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                process.getInputStream().close();
                process.getErrorStream().close();
                out.join(5000);
                err.join(5000);
                assertFalse(out.isAlive());
                assertFalse(err.isAlive());
            }
        }

        @Override
        public void close() throws IOException {
            server.stop(0);
            executor.close();
            vault.close();
            owner.close();
        }
    }

    private SSLContext tls() throws Exception {
        final var file = home.resolve("tls.p12");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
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
                        "SAN=DNS:localhost",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        file.toString(),
                        "-storepass",
                        "test-password",
                        "-keypass",
                        "test-password",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(home.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        final var store = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(file)) {
            store.load(input, "test-password".toCharArray());
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "test-password".toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var result = SSLContext.getInstance("TLS");
        result.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return result;
    }

    private Path directory(final String prefix) throws IOException {
        return Files.createTempDirectory(
                home, prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, US_ASCII).strip();
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
