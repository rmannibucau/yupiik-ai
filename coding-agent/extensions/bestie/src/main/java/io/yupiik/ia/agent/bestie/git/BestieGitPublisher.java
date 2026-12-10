/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static java.nio.charset.StandardCharsets.US_ASCII;

import io.yupiik.ia.agent.gitproxy.GitFetchProtocol;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.GitPackPreflight;
import io.yupiik.ia.agent.gitproxy.GitPublicationObservation;
import io.yupiik.ia.agent.gitproxy.GitPublicationProtocol;
import io.yupiik.ia.agent.gitproxy.GitPublicationTransport;
import io.yupiik.ia.agent.gitproxy.GitReceiverAdvertisement;
import io.yupiik.ia.agent.gitproxy.GitStagingRepository;
import io.yupiik.ia.agent.gitproxy.GitUploadQuarantine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;

/**
 * Controller-owned bounded publication transaction. Credentials and authority callbacks belong to
 * the host, never to task arguments. This class uses real authenticated discovery, fetch and
 * receive-pack; acknowledgments alone never confirm a transaction. No uncertain request is resent.
 * The configured receiver must independently qualify ordinary Git expected-old compare-and-swap;
 * protocol advertisement is not evidence of its implementation or permission to write.
 */
public final class BestieGitPublisher {
    private final BestieGitPublicationLedger ledger;
    private final LongSupplier revision;
    private final Path privateRoot;
    private final GitPackNativeIndex indexer;
    private final GitOutboundPack outbound;
    private final SSLContext tls;

    public BestieGitPublisher(
            final BestieGitPublicationLedger ledger,
            final LongSupplier revision,
            final Path privateRoot,
            final GitPackNativeIndex indexer,
            final GitOutboundPack outbound,
            final SSLContext tls) {
        this.ledger = Objects.requireNonNull(ledger);
        this.revision = Objects.requireNonNull(revision);
        this.privateRoot = Objects.requireNonNull(privateRoot);
        this.indexer = Objects.requireNonNull(indexer);
        this.outbound = Objects.requireNonNull(outbound);
        this.tls = Objects.requireNonNull(tls);
    }

    /** Exact trusted owner binding, not a worker-supplied URL or an inferred receiver capability. */
    public record Repository(
            String id, URI uri, String ref, String authorityFingerprint, ReceiverContract receiverContract) {
        public Repository {
            Objects.requireNonNull(id);
            Objects.requireNonNull(uri);
            Objects.requireNonNull(ref);
            Objects.requireNonNull(authorityFingerprint);
            Objects.requireNonNull(receiverContract);
        }
    }

    public enum ReceiverContract {
        QUALIFIED_GIT_EXPECTED_OLD
    }

    /** Host checks policy, invocation/session, credential incarnation and repository/ref claims. */
    @FunctionalInterface
    public interface Authority {
        void check(Repository repository, boolean mutation) throws IOException;
    }

    /** Authenticated observation reduced to the one owner-selected existing branch. */
    public static final class Advertisement {
        private final String expectedOld;
        private final byte[] body;

        private Advertisement(final String expectedOld, final byte[] body) {
            this.expectedOld = expectedOld;
            this.body = body.clone();
        }

        public String expectedOld() {
            return expectedOld;
        }

        public byte[] body() {
            return body.clone();
        }
    }

    public Advertisement advertisement(
            final Repository repository,
            final GitPackPreflight.Limits limits,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled)
            throws IOException {
        final var deadline = deadline(limits.timeout());
        authority.check(repository, false);
        final var head = discover(repository, limits, authorization, authority, cancelled, deadline)
                .head(repository.ref());
        final var payload = (head + ' ' + repository.ref() + "\0report-status object-format=sha1\n").getBytes(US_ASCII);
        final var body = new ByteArrayOutputStream();
        body.writeBytes("001f# service=git-receive-pack\n0000".getBytes(US_ASCII));
        body.writeBytes(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        body.writeBytes(payload);
        body.writeBytes("0000".getBytes(US_ASCII));
        authority.check(repository, false);
        check(cancelled, deadline);
        return new Advertisement(head, body.toByteArray());
    }

    /** Only this publisher can create prepared requests from an authenticated remote base. */
    public static final class Prepared {
        private final Repository repository;
        private final GitPublicationProtocol.Request request;
        private final BestieGitPublicationLedger.Intent intent;
        private final AtomicBoolean attempted = new AtomicBoolean();

        private Prepared(
                final Repository repository,
                final GitPublicationProtocol.Request request,
                final BestieGitPublicationLedger.Intent intent) {
            this.repository = repository;
            this.request = request;
            this.intent = intent;
        }

        public BestieGitPublicationLedger.Intent intent() {
            return intent;
        }
    }

    /** All local native work and network acquisition share one shrinking operation deadline. */
    public Prepared prepare(
            final Repository repository,
            final String run,
            final String operation,
            final String expectedOld,
            final byte[] uploadedRequest,
            final List<String> allowedPaths,
            final GitPackPreflight.Limits limits,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled)
            throws IOException {
        Objects.requireNonNull(repository);
        final var deadline = deadline(limits.timeout());
        authority.check(repository, false);
        final var advertised = discover(repository, limits, authorization, authority, cancelled, deadline);
        advertised.requireHead(repository.ref(), expectedOld);
        final var base = fetch(repository, expectedOld, limits, authorization, authority, cancelled, deadline);
        try (final var trustedBase = GitUploadQuarantine.receive(
                        privateRoot,
                        baseUpload(repository.ref(), expectedOld, base.pack()),
                        repository.ref(),
                        "f".repeat(40).equals(expectedOld) ? "e".repeat(40) : "f".repeat(40),
                        limits.packBytes());
                final var upload = GitUploadQuarantine.receive(
                        privateRoot, uploadedRequest, repository.ref(), expectedOld, limits.packBytes());
                final var stage = GitStagingRepository.create(
                        privateRoot, trustedBase, upload, expectedOld, indexer, remaining(limits, deadline))) {
            final var reconstructed = outbound.build(stage, List.copyOf(allowedPaths), remaining(limits, deadline));
            final var request = GitPublicationProtocol.prepare(repository.ref(), expectedOld, reconstructed);
            authority.check(repository, false);
            check(cancelled, deadline);
            return new Prepared(
                    repository,
                    request,
                    BestieGitPublicationLedger.Intent.prepared(
                            run, operation, repository.id(), bindingFingerprint(repository), request));
        }
    }

    /** Exactly one dispatch, with durable UNCERTAIN committed at the final transport boundary. */
    public BestieGitPublicationLedger.Publication publish(
            final Prepared prepared,
            final BestieGitPublicationLedger.Limits allowance,
            final GitPackPreflight.Limits bounds,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled)
            throws IOException {
        Objects.requireNonNull(prepared);
        if (!prepared.attempted.compareAndSet(false, true)) {
            throw new IllegalStateException("Prepared publication already attempted; reconcile without resend");
        }
        final var existing = ledger.inspect(prepared.intent.run());
        if (existing != null && existing.publications().containsKey(prepared.intent.operation())) {
            final var prior = existing.publications().get(prepared.intent.operation());
            if (!prior.intent().equals(prepared.intent)) {
                throw new SecurityException("Publication identity changed");
            }
            return prior;
        }
        final var deadline = deadline(bounds.timeout());
        authority.check(prepared.repository, true);
        discover(prepared.repository, bounds, authorization, authority, cancelled, deadline)
                .requireHead(prepared.intent.ref(), prepared.intent.expectedOld());
        ledger.reserve(prepared.intent, allowance, revision.getAsLong());
        try (final var transport = transport(
                prepared.repository,
                bounds,
                authorization,
                () -> {
                    authority.check(prepared.repository, true);
                    check(cancelled, deadline);
                    final var dispatch = ledger.begin(prepared.intent, prepared.request.body(), revision.getAsLong());
                    if (!Arrays.equals(dispatch.takeBody(), prepared.request.body())) {
                        throw new SecurityException("Publication body changed");
                    }
                },
                deadline)) {
            GitPublicationProtocol.requireAcknowledged(
                    transport.publish(prepared.request, cancelled), prepared.intent.ref());
        } catch (final IOException failure) {
            // Lost response or explicit denial cannot authorize another write. Fresh independent
            // observation below is the only success path; unavailable observation leaves debt.
        }
        try {
            return reconcile(
                    prepared.repository, prepared.intent, bounds, authorization, authority, cancelled, deadline);
        } catch (final IOException failure) {
            return ledger.inspect(prepared.intent.run()).publications().get(prepared.intent.operation());
        }
    }

    /** Restart-safe read-only recovery. Never calls begin/publish or refunds the attempt allowance. */
    public BestieGitPublicationLedger.Publication reconcile(
            final Repository repository,
            final BestieGitPublicationLedger.Intent intent,
            final GitPackPreflight.Limits bounds,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled)
            throws IOException {
        return reconcile(repository, intent, bounds, authorization, authority, cancelled, deadline(bounds.timeout()));
    }

    private BestieGitPublicationLedger.Publication reconcile(
            final Repository repository,
            final BestieGitPublicationLedger.Intent intent,
            final GitPackPreflight.Limits bounds,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled,
            final long deadline)
            throws IOException {
        check(cancelled, deadline);
        if (!repository.id().equals(intent.repository())
                || !repository.ref().equals(intent.ref())
                || !bindingFingerprint(repository).equals(intent.authorityFingerprint())) {
            throw new SecurityException("Reconciliation repository authority changed");
        }
        final var account = ledger.inspect(intent.run());
        if (account == null
                || !account.publications().containsKey(intent.operation())
                || !account.publications().get(intent.operation()).intent().equals(intent)) {
            throw new SecurityException("Missing exact durable publication intent");
        }
        final var advertisement = discover(repository, bounds, authorization, authority, cancelled, deadline);
        advertisement.requireHead(intent.ref(), intent.candidate());
        final var fetched =
                fetch(repository, intent.candidate(), bounds, authorization, authority, cancelled, deadline);
        final var observation = GitPublicationObservation.verify(
                intent.ref(),
                intent.candidate(),
                intent.tree(),
                intent.requestDigest(),
                advertisement,
                fetched.commit());
        // Observe again after object acquisition; an intervening ref change never becomes confirmation.
        discover(repository, bounds, authorization, authority, cancelled, deadline)
                .requireHead(intent.ref(), observation.commit());
        authority.check(repository, false);
        check(cancelled, deadline);
        return ledger.confirm(
                intent.run(),
                intent.operation(),
                observation.ref(),
                observation.commit(),
                observation.tree(),
                revision.getAsLong());
    }

    private GitReceiverAdvertisement discover(
            final Repository repository,
            final GitPackPreflight.Limits limits,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled,
            final long deadline)
            throws IOException {
        try (final var transport =
                transport(repository, limits, authorization, () -> authority.check(repository, false), deadline)) {
            return GitReceiverAdvertisement.parse(transport.advertisement(cancelled));
        }
    }

    private GitFetchProtocol.Result fetch(
            final Repository repository,
            final String object,
            final GitPackPreflight.Limits limits,
            final Supplier<String> authorization,
            final Authority authority,
            final BooleanSupplier cancelled,
            final long deadline)
            throws IOException {
        try (final var transport =
                transport(repository, limits, authorization, () -> authority.check(repository, false), deadline)) {
            return GitFetchProtocol.response(
                    object, transport.fetch(object, cancelled), remaining(limits, deadline), cancelled);
        }
    }

    private GitPublicationTransport transport(
            final Repository repository,
            final GitPackPreflight.Limits bounds,
            final Supplier<String> authorization,
            final GitPublicationTransport.DispatchAuthority authority,
            final long deadline)
            throws IOException {
        return new GitPublicationTransport(
                repository.uri(),
                tls,
                new GitPublicationTransport.Limits(
                        bounds.packBytes() + 1028,
                        32768,
                        Math.max(1024 * 1024, bounds.packBytes() + 8),
                        4096,
                        duration(deadline)),
                authorization,
                authority);
    }

    private static byte[] baseUpload(final String ref, final String base, final byte[] pack) {
        final var old = "f".repeat(40).equals(base) ? "e".repeat(40) : "f".repeat(40);
        final var payload = (old + ' ' + base + ' ' + ref + "\0report-status").getBytes(US_ASCII);
        final var body = new ByteArrayOutputStream();
        body.writeBytes(String.format(Locale.ROOT, "%04x", payload.length + 4).getBytes(US_ASCII));
        body.writeBytes(payload);
        body.writeBytes("0000".getBytes(US_ASCII));
        body.writeBytes(pack);
        return body.toByteArray();
    }

    private static String bindingFingerprint(final Repository repository) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest((repository.authorityFingerprint()
                                            + '\n'
                                            + repository.id()
                                            + '\n'
                                            + repository.uri().toASCIIString()
                                            + '\n'
                                            + repository.ref()
                                            + '\n'
                                            + repository.receiverContract().name())
                                    .getBytes(US_ASCII)));
        } catch (final NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Required SHA-256 unavailable", unavailable);
        }
    }

    private static GitPackPreflight.Limits remaining(final GitPackPreflight.Limits limits, final long deadline)
            throws IOException {
        return new GitPackPreflight.Limits(
                limits.packBytes(), limits.objects(), limits.objectBytes(), limits.expandedBytes(), duration(deadline));
    }

    private static long deadline(final Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    private static Duration duration(final long deadline) throws IOException {
        final var remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new IOException("Publication deadline exhausted");
        }
        return Duration.ofNanos(remaining);
    }

    private static void check(final BooleanSupplier cancelled, final long deadline) throws IOException {
        duration(deadline);
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new IOException("Publication cancelled");
        }
    }
}
