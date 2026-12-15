/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.ia.agent.bestie.cli.BestieGitReconcileCommand;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Commit;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.RunStatus;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Synthetic HTTPS packets and real journal/vault only: no Git repository, subprocess Git or publication. */
@Timeout(60)
class BestieGitReconciliationTest {
    private static final String REF = "refs/heads/topic";
    private static final String AUTH = "Bearer synthetic-owner-reconciliation";
    private static final String TREE = "a".repeat(40);
    private static final byte[] COMMIT = ("tree " + TREE + "\n\nsynthetic commit\n").getBytes(US_ASCII);
    private static final byte[] BODY = {42};

    @TempDir
    Path home;

    @Test
    void restartObservesExistingOperationWithoutResendingOrClosingAnyUnknownDebt() throws Exception {
        try (final var fixture = new Fixture()) {
            // Both the invocation deadline and original write allowance can expire. Observation
            // is not a continuation and must neither renew them nor infer process termination.
            fixture.support.clock().set(600_000);
            final var before = fixture.coordinator().read().state();
            final var debts =
                    fixture.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND, BestieGitResourceReceipt.KIND));
            try (final var restarted = fixture.service()) {
                final var receipt = restarted.reconcile(fixture.coordinator(), "run", "operation");
                assertFalse(receipt.alreadyConfirmed());
                assertEquals(
                        BestieGitPublicationLedger.State.CONFIRMED,
                        receipt.publication().state());
                assertEquals(2, fixture.discoveries.get());
                assertEquals(1, fixture.fetches.get());
                assertEquals(0, fixture.writes.get());
                assertFalse(restarted.attemptResourcesDrained(fixture.run));
                assertFalse(restarted.attemptEffectsResolved(fixture.run));
            }
            assertEquals(before, fixture.coordinator().read().state());
            assertTrue(before.runs().get("run").claimsHeld());
            assertTrue(before.runs().get("run").cancelRequested());
            final var afterDebts =
                    fixture.records.readView(Set.of(BestieGitReadOnlyReceipt.KIND, BestieGitResourceReceipt.KIND));
            assertEquals(
                    debts.snapshot().entries().stream()
                            .filter(e ->
                                    e.kind().startsWith("git-") && !e.kind().equals("git-publication-ledger"))
                            .toList(),
                    afterDebts.snapshot().entries().stream()
                            .filter(e ->
                                    e.kind().startsWith("git-") && !e.kind().equals("git-publication-ledger"))
                            .toList());
            final var account = fixture.ledger().inspect("run");
            assertEquals(fixture.allowance(), account.limits());
            assertEquals(1, account.publications().size());
            assertThrows(
                    IllegalStateException.class,
                    () -> fixture.ledger().begin(fixture.intent, BODY, fixture.revision()));
            final var revision = fixture.revision();
            try (final var restarted = fixture.service()) {
                assertTrue(restarted
                        .reconcile(fixture.coordinator(), "run", "operation")
                        .alreadyConfirmed());
                assertFalse(restarted.attemptResourcesDrained(fixture.run));
                assertFalse(restarted.attemptEffectsResolved(fixture.run));
            }
            assertEquals(revision, fixture.revision(), "Existing successful receipt is a no-write replay");
            assertEquals(2, fixture.discoveries.get(), "Successful receipt replay does not rediscover");
            assertEquals(1, fixture.fetches.get());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "uri",
                "ref",
                "config",
                "credential",
                "revoked",
                "locked",
                "run",
                "operation",
                "reserved",
                "anonymous"
            })
    void deniesSubstitutionAndLostAuthorityBeforeAnyNetworkOrLedgerMutation(final String change) throws Exception {
        try (final var fixture = new Fixture()) {
            String run = "run";
            String operation = "operation";
            switch (change) {
                case "uri" -> fixture.changeGrant(fixture.grant(false, fixture.upstream + "/other", REF, "v1", true));
                case "ref" ->
                    fixture.changeGrant(fixture.grant(false, fixture.upstream, "refs/heads/other", "v1", true));
                case "config" -> fixture.changeGrant(fixture.grant(false, fixture.upstream, REF, "v2", true));
                case "credential" ->
                    fixture.vault
                            .management()
                            .put(
                                    "GIT_AUTH",
                                    AUTH.toCharArray(),
                                    fixture.vault.management().list().revision());
                case "revoked" -> fixture.changeGrant(fixture.grant(false, fixture.upstream, REF, "v1", false));
                case "locked" -> fixture.vault.close();
                case "run" -> run = "sibling";
                case "operation" -> operation = "sibling";
                case "reserved" -> {
                    operation = "reserved";
                    // A distinct run demonstrates that RESERVED is not dispatched/observable authority.
                    fixture.reserveOnly();
                }
                case "anonymous" -> {
                    fixture.changeGrant(fixture.grant(true, fixture.upstream, REF, "v1", true));
                    fixture.repinRun();
                }
                default -> throw new AssertionError(change);
            }
            final var selectedRun = run;
            final var selectedOperation = operation;
            final var revision = fixture.revision();
            try (final var service = fixture.service()) {
                assertThrows(
                        SecurityException.class,
                        () -> service.reconcile(fixture.coordinator(), selectedRun, selectedOperation));
            }
            assertEquals(revision, fixture.revision());
            assertEquals(0, fixture.discoveries.get());
            assertEquals(0, fixture.fetches.get());
            assertEquals(0, fixture.writes.get());
            assertEquals(
                    BestieGitPublicationLedger.State.UNCERTAIN,
                    fixture.ledger()
                            .inspect("run")
                            .publications()
                            .get("operation")
                            .state());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-head", "wrong-tree", "recheck", "remote-credential", "revoked-during-fetch"})
    void failedIndependentObservationRetainsUncertainty(final String failure) throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.responseMode = failure;
            final var revision = fixture.revision();
            try (final var service = fixture.service()) {
                assertThrows(
                        RuntimeException.class, () -> service.reconcile(fixture.coordinator(), "run", "operation"));
                assertFalse(service.attemptResourcesDrained(fixture.run));
                assertFalse(service.attemptEffectsResolved(fixture.run));
            }
            assertEquals(revision, fixture.revision());
            assertEquals(
                    BestieGitPublicationLedger.State.UNCERTAIN,
                    fixture.ledger()
                            .inspect("run")
                            .publications()
                            .get("operation")
                            .state());
            assertEquals(0, fixture.writes.get());
            assertEquals(
                    switch (failure) {
                        case "remote-credential" -> 0;
                        case "recheck" -> 2;
                        default -> 1;
                    },
                    fixture.discoveries.get());
            assertEquals(
                    failure.equals("remote-credential") || failure.equals("wrong-head") ? 0 : 1, fixture.fetches.get());
        }
    }

    @Test
    void commandSelectsOnlyExactExistingIdentityAndReturnsPublicationOnlyDto() throws Exception {
        try (final var fixture = new Fixture();
                final var service = fixture.service();
                final var output = new ByteArrayOutputStream();
                final var stream = new PrintStream(output, true, US_ASCII)) {
            final var stdout = new Stdout(stream);
            final var command = new BestieGitReconcileCommand(
                    new BestieGitReconcileCommand.Conf("run", "operation"),
                    fixture.coordinator(),
                    service,
                    fixture.support.mapper(),
                    stdout);
            command.run();
            final var receipt = fixture.support
                    .mapper()
                    .fromString(
                            BestieGitReconciliation.class,
                            output.toString(US_ASCII).strip());
            assertEquals(fixture.intent, receipt.publication().intent());
            assertFalse(receipt.alreadyConfirmed());
            assertFalse(output.toString(US_ASCII).contains(AUTH));
            assertFalse(output.toString(US_ASCII).contains(fixture.upstream));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BestieGitReconcileCommand(
                                    new BestieGitReconcileCommand.Conf(null, "operation"),
                                    fixture.coordinator(),
                                    service,
                                    fixture.support.mapper(),
                                    stdout)
                            .run());
            assertEquals(0, fixture.writes.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"uri", "ref"})
    void exactLedgerBindingRejectsForgedRetainedUriOrRefEvenWhenCurrentPolicyMatchesIt(final String change)
            throws Exception {
        try (final var fixture = new Fixture()) {
            fixture.changeGrant(fixture.grant(
                    false,
                    change.equals("uri") ? fixture.upstream + "/other" : fixture.upstream,
                    change.equals("ref") ? "refs/heads/other" : REF,
                    "v1",
                    true));
            fixture.repinRun();
            try (final var service = fixture.service()) {
                assertThrows(
                        SecurityException.class, () -> service.reconcile(fixture.coordinator(), "run", "operation"));
            }
            assertEquals(0, fixture.discoveries.get());
        }
    }

    @Test
    void successfulReceiptStillRequiresCurrentCredentialAuthority() throws Exception {
        try (final var fixture = new Fixture();
                final var service = fixture.service()) {
            service.reconcile(fixture.coordinator(), "run", "operation");
            fixture.vault
                    .management()
                    .put(
                            "GIT_AUTH",
                            AUTH.toCharArray(),
                            fixture.vault.management().list().revision());
            final var revision = fixture.revision();
            assertThrows(SecurityException.class, () -> service.reconcile(fixture.coordinator(), "run", "operation"));
            assertEquals(revision, fixture.revision());
            assertEquals(2, fixture.discoveries.get());
            assertEquals(1, fixture.fetches.get());
            assertEquals(0, fixture.writes.get());
        }
    }

    @Test
    void busyOwnerGateFailsWithoutWaitingAndNonPrivateHomeIsDenied() throws Exception {
        try (final var fixture = new Fixture();
                final var service = fixture.service();
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var acquired = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var holder = executor.submit(() -> {
                try (final var lease = fixture.gate.exclusive()) {
                    lease.verify();
                    acquired.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                }
                return null;
            });
            try {
                assertTrue(acquired.await(5, TimeUnit.SECONDS));
                assertTimeoutPreemptively(
                        Duration.ofSeconds(2),
                        () -> assertThrows(
                                IllegalStateException.class,
                                () -> service.reconcile(fixture.coordinator(), "run", "operation")));
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-x---"));
            try {
                assertThrows(
                        RuntimeException.class, () -> service.reconcile(fixture.coordinator(), "run", "operation"));
            } finally {
                Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
            }
            assertEquals(0, fixture.discoveries.get());
            assertEquals(0, fixture.fetches.get());
            assertEquals(0, fixture.writes.get());
        }
    }

    private final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support = new ArtifactTestSupport(home);
        private final KnowledgeRecords records = new KnowledgeRecords(support.journal(), support.mapper());
        private final ServiceAdmissionGate gate = new ServiceAdmissionGate(home, support.journal(), support.mapper());
        private final Pkcs12Vault vault;
        private final BestieGitPolicy policy;
        private final HttpsServer receiver;
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final SSLContext tls;
        private final String upstream;
        private final String candidate;
        private final TaskDefinition task;
        private final BestieGitPublicationLedger.Intent intent;
        private final AtomicInteger discoveries = new AtomicInteger();
        private final AtomicInteger fetches = new AtomicInteger();
        private final AtomicInteger writes = new AtomicInteger();
        private volatile String responseMode = "normal";
        private volatile Map<String, Object> configuration;
        private Run run;

        private Fixture() throws Exception {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
            tls = tls();
            candidate = objectId(COMMIT);
            receiver = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            receiver.setHttpsConfigurator(new HttpsConfigurator(tls));
            receiver.setExecutor(executor);
            upstream = "https://localhost:" + receiver.getAddress().getPort() + "/repository.git";
            receiver.createContext("/repository.git/", exchange -> {
                try (exchange) {
                    if (!AUTH.equals(exchange.getRequestHeaders().getFirst("Authorization"))
                            || responseMode.equals("remote-credential")) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    final byte[] bytes;
                    final String type;
                    if (exchange.getRequestURI().getPath().endsWith("/info/refs")) {
                        final var count = discoveries.incrementAndGet();
                        assertEquals("GET", exchange.getRequestMethod());
                        assertEquals(
                                "service=git-receive-pack",
                                exchange.getRequestURI().getRawQuery());
                        final var head =
                                responseMode.equals("wrong-head") || responseMode.equals("recheck") && count == 2
                                        ? "b".repeat(40)
                                        : candidate;
                        bytes = advertisement(head);
                        type = "application/x-git-receive-pack-advertisement";
                    } else if (exchange.getRequestURI().getPath().endsWith("/git-upload-pack")) {
                        fetches.incrementAndGet();
                        assertEquals("POST", exchange.getRequestMethod());
                        assertEquals(
                                "0032want " + candidate + "\n00000009done\n",
                                new String(exchange.getRequestBody().readNBytes(1024), US_ASCII));
                        if (responseMode.equals("revoked-during-fetch")) {
                            changeGrant(grant(false, upstream, REF, "v1", false));
                        }
                        bytes = fetchResponse(
                                responseMode.equals("wrong-tree")
                                        ? ("tree " + "b".repeat(40) + "\n\nwrong\n").getBytes(US_ASCII)
                                        : COMMIT);
                        type = "application/x-git-upload-pack-result";
                    } else {
                        writes.incrementAndGet();
                        exchange.sendResponseHeaders(405, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type", type);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (final Exception failure) {
                    throw new IOException(failure);
                }
            });
            receiver.start();
            vault = new Pkcs12Vault(
                    Files.createDirectory(
                            home.resolve("vault"),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))),
                    (policy, purpose) -> CompletableFuture.completedFuture("synthetic-password".toCharArray()),
                    new VaultUnlock.Policy(true),
                    () -> {});
            vault.management()
                    .put(
                            "GIT_AUTH",
                            AUTH.toCharArray(),
                            vault.management().list().revision());
            changeGrant(grant(false, upstream, REF, "v1", true));
            policy = new BestieGitPolicy(
                    () -> new BestieConfigurationService.Resolved(configuration, Map.of(), null, null, null),
                    () -> vault,
                    support.mapper());
            task = support.mapper().fromString(TaskDefinition.class, """
          {"name":"fixture","agent":"agent","project":"project","prompt":"synthetic",
           "executionPolicy":"policy","mode":"build","modelRef":"$fixture/model",
           "restrictions":{"tools":["bash"],"gitGrants":["origin"]},
           "limits":{"maxDuration":"PT5M","maxInvocationDuration":"PT1M","maxModelRoundsPerInvocation":1,
             "maxRequests":1,"maxInputTokens":1,"maxOutputTokens":1,"maxToolCalls":1,
             "maxResultBytes":1024,"maxArtifactBytes":1024}}
          """);
            repinRun();
            final var selection = selectionFingerprint(policy.retained(run.spec()));
            intent = new BestieGitPublicationLedger.Intent(
                    "run",
                    "operation",
                    "origin",
                    REF,
                    "b".repeat(40),
                    candidate,
                    TREE,
                    KnowledgeCatalog.claimDigest(selection + '\n' + "origin" + '\n' + upstream + '\n' + REF
                            + "\nQUALIFIED_GIT_EXPECTED_OLD"),
                    sha256(BODY),
                    BODY.length);
            ledger().reserve(intent, allowance(), revision());
            ledger().begin(intent, BODY, revision());
            final var identity = new BestieGitSessionBinding.InvocationIdentity(
                    "run", "attempt", 1, "old-boot", 999999, "1970-01-01T00:00:00Z");
            records.commit(
                    KnowledgeRecords.transaction(),
                    revision(),
                    BestieGitResourceReceipt.KIND,
                    "attempt",
                    new BestieGitResourceReceipt(1, identity, false));
            records.commit(
                    KnowledgeRecords.transaction(),
                    revision(),
                    BestieGitReadOnlyReceipt.KIND,
                    "attempt",
                    new BestieGitReadOnlyReceipt(
                            1, identity, "session", selection, "old-scope", BestieGitReadOnlyReceipt.State.PENDING));
        }

        private void repinRun() {
            final var spec = new RunSpec(
                    "definition",
                    "t1",
                    "c1",
                    task,
                    Map.of(),
                    Map.of(BestieGitPolicy.PIN, support.mapper().toString(policy.select(task))),
                    List.of("git:origin:" + REF),
                    "1970-01-01T00:00:01Z",
                    null,
                    "agent-task",
                    null);
            run = new Run(
                    "run",
                    spec,
                    "owner",
                    "intent",
                    RunStatus.RUNNING,
                    1,
                    1,
                    true,
                    true,
                    "attempt",
                    "old-boot",
                    999999,
                    "1970-01-01T00:00:00Z",
                    "1970-01-01T00:00:10Z",
                    "1970-01-01T00:01:00Z",
                    null,
                    null,
                    Map.of(),
                    null);
            coordinator().publish(revision(), new Commit(Map.of("run", run), Map.of(), Map.of(), Map.of()));
        }

        private BestieGitPolicy.Grant grant(
                final boolean anonymous,
                final String uri,
                final String ref,
                final String revision,
                final boolean enabled) {
            return new BestieGitPolicy.Grant(
                    revision,
                    enabled,
                    "origin",
                    uri,
                    "mediated-publication",
                    anonymous,
                    anonymous ? null : "GIT_AUTH",
                    anonymous ? null : "authorization-header",
                    new BestieGitPolicy.Publication(
                            ref, List.of("src/"), 2, allowance().deadline(), "QUALIFIED_GIT_EXPECTED_OLD"));
        }

        @SuppressWarnings("unchecked")
        private void changeGrant(final BestieGitPolicy.Grant grant) {
            configuration = (Map<String, Object>) support.mapper()
                    .fromString(
                            Object.class,
                            support.mapper()
                                    .toString(Map.of(
                                            "bestie",
                                            Map.of(
                                                    "git",
                                                    new BestieGitPolicy.Settings(true, Map.of("origin", grant)),
                                                    "executionPolicies",
                                                    Map.of("policy", Map.of("gitGrants", List.of("origin")))))));
        }

        private void reserveOnly() {
            ledger().reserve(
                            new BestieGitPublicationLedger.Intent(
                                    "run",
                                    "reserved",
                                    "origin",
                                    "refs/heads/other",
                                    intent.expectedOld(),
                                    intent.candidate(),
                                    intent.tree(),
                                    intent.authorityFingerprint(),
                                    intent.requestDigest(),
                                    intent.requestBytes()),
                            allowance(),
                            revision());
        }

        private BestieGitPublicationLedger.Limits allowance() {
            return new BestieGitPublicationLedger.Limits(2, "1970-01-01T00:05:00Z");
        }

        private BestieGitPublicationLedger ledger() {
            return new BestieGitPublicationLedger(support.journal(), support.mapper(), support.clock());
        }

        private CoordinatorRecords coordinator() {
            return new CoordinatorRecords(support.journal(), support.mapper());
        }

        private long revision() {
            return support.journal().snapshot().revision();
        }

        private BestieGitService service() {
            final var ledger = ledger();
            // Reconciliation never invokes the native indexer/outbound builder or creates scratch.
            return new BestieGitService(
                    home,
                    policy,
                    new SecretRegistry(null, List.of(), null, List.of()),
                    support.clock(),
                    tls,
                    records,
                    gate,
                    ledger,
                    () -> new BestieGitPublisher(
                            ledger,
                            this::revision,
                            home.resolve("unused-scratch"),
                            new GitPackNativeIndex(
                                    Path.of("/usr/bin/git"), Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                            new GitOutboundPack(
                                    Path.of("/usr/bin/git"), Path.of("/usr/bin/bwrap"), Path.of("/usr/bin/prlimit")),
                            tls));
        }

        @Override
        public void close() {
            receiver.stop(0);
            executor.close();
            vault.close();
            support.close();
        }
    }

    private static String selectionFingerprint(final BestieGitPolicy.Pin pin) {
        final var uri = pin.grants().get("origin").grant().upstream();
        final var actual =
                KnowledgeCatalog.claimDigest("git-actual-grants-v1\n6:origin:" + uri.length() + ':' + uri + ":true\n");
        return KnowledgeCatalog.claimDigest(actual + "\norigin:" + pin.grants().get("origin") + '\n');
    }

    private static byte[] advertisement(final String head) {
        final var out = new ByteArrayOutputStream();
        packet(out, "# service=git-receive-pack\n");
        out.writeBytes("0000".getBytes(US_ASCII));
        packet(out, head + ' ' + REF + "\0report-status object-format=sha1\n");
        out.writeBytes("0000".getBytes(US_ASCII));
        return out.toByteArray();
    }

    private static void packet(final ByteArrayOutputStream out, final String text) {
        final var bytes = text.getBytes(US_ASCII);
        out.writeBytes(String.format(Locale.ROOT, "%04x", bytes.length + 4).getBytes(US_ASCII));
        out.writeBytes(bytes);
    }

    private static String objectId(final byte[] content) throws Exception {
        final var hash = MessageDigest.getInstance("SHA-1");
        hash.update(("commit " + content.length + '\0').getBytes(US_ASCII));
        return HexFormat.of().formatHex(hash.digest(content));
    }

    private static String sha256(final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] fetchResponse(final byte[] content) throws Exception {
        final var pack = new ByteArrayOutputStream();
        pack.writeBytes(new byte[] {'P', 'A', 'C', 'K', 0, 0, 0, 2, 0, 0, 0, 1});
        int remaining = content.length >>> 4;
        pack.write(16 | (content.length & 15) | (remaining == 0 ? 0 : 128));
        while (remaining != 0) {
            final int bits = remaining & 127;
            remaining >>>= 7;
            pack.write(bits | (remaining == 0 ? 0 : 128));
        }
        try (final var deflater = new DeflaterOutputStream(pack)) {
            deflater.write(content);
        }
        final var body = pack.toByteArray();
        final var out = new ByteArrayOutputStream();
        out.writeBytes("0008NAK\n".getBytes(US_ASCII));
        out.writeBytes(body);
        out.writeBytes(MessageDigest.getInstance("SHA-1").digest(body));
        return out.toByteArray();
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
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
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
}
