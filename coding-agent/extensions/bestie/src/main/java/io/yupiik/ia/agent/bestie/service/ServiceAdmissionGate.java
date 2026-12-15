/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** OS exclusion orders handoffs; only journal commits publish authority. No marker is authority. */
public final class ServiceAdmissionGate {
    /** Runtime authority carries the same home gate through the existing canonical access binding. */
    public interface Bound {
        ServiceAdmissionGate serviceGate();
    }

    private static final Map<Path, LocalLock> LOCKS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Map<Path, Hold>> HELD = ThreadLocal.withInitial(HashMap::new);
    private static final Map<Path, Map<String, ServiceOwnerControl>> OWNERS = new ConcurrentHashMap<>();
    private final Path home;
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final AtomicInteger ownerCursor = new AtomicInteger();

    public ServiceAdmissionGate(final Path home, final BestieJournal journal, final JsonMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper);
        this.home = home.toAbsolutePath().normalize();
        this.journal = Objects.requireNonNull(journal);
    }

    public Path home() {
        return home;
    }

    public <T> T admitted(final Supplier<T> action) {
        try (final var ignored = exclusive()) {
            ignored.verify();
            requireOpen();
            return action.get();
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public void requireOpen() {
        verifyHeld();
        if (state().fenced()) {
            throw new BestieJournal.JournalException("not-ready", "Service admissions are durably fenced");
        }
    }

    /** A retained OS lease prevents revision-checked resume/replacement through destructive removal. */
    public Lease exclusive() {
        return acquire(false);
    }

    public Lease tryExclusive() {
        return acquire(true);
    }

    private Lease acquire(final boolean nonblocking) {
        final var holds = HELD.get();
        final var current = holds.get(home);
        if (current != null) {
            verifyHeld();
            current.references++;
            return new Lease(current);
        }
        // Count waiters as well as holders so cleanup cannot split exclusion for the same home.
        final var local = LOCKS.compute(home, (path, existing) -> {
            final var retained = existing == null ? new LocalLock() : existing;
            retained.references++;
            return retained;
        });
        if (nonblocking) {
            if (!local.lock.tryLock()) {
                releaseLocal();
                throw new IllegalStateException("Service admission gate busy");
            }
        } else {
            local.lock.lock();
        }
        FileChannel channel = null;
        try {
            journal.snapshot(); // provisions private ancestors through the existing journal authority
            final var directory = home.resolve("state/service");
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(
                        directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            privatePath(directory, true);
            final var path = directory.resolve("gate.lock");
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createFile(
                            path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                } catch (final FileAlreadyExistsException raced) {
                    // Another JVM may have provisioned the same private inode.
                }
            }
            final var before = privatePath(path, false);
            if (!before.isRegularFile()) {
                throw new IOException("Service gate must be a regular inode");
            }
            channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            final var lock = nonblocking ? channel.tryLock() : channel.lock();
            if (lock == null) {
                throw new IOException("Service admission gate busy");
            }
            if (!before.fileKey().equals(privatePath(path, false).fileKey())) {
                lock.close();
                throw new IOException("Service gate inode changed");
            }
            final var hold = new Hold(local, channel, lock, path, before.fileKey());
            holds.put(home, hold);
            return new Lease(hold);
        } catch (final IOException | RuntimeException failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (final IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            local.lock.unlock();
            releaseLocal();
            if (failure instanceof IOException io) {
                throw new UncheckedIOException(io);
            }
            throw (RuntimeException) failure;
        }
    }

    private void releaseLocal() {
        LOCKS.compute(home, (path, current) -> --current.references == 0 ? null : current);
    }

    public static PosixFileAttributes privatePath(final Path path, final boolean directory) throws IOException {
        for (var ancestor = path; ancestor != null; ancestor = ancestor.getParent()) {
            if (Files.isSymbolicLink(ancestor)) {
                throw new IOException("Symlink in service control path");
            }
        }
        final var attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        final var owner = path.getFileSystem()
                .getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!attributes.owner().equals(owner)
                || (directory && !attributes.isDirectory())
                || (!directory
                        && !Integer.valueOf(1)
                                .equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)))
                || !attributes
                        .permissions()
                        .equals(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"))) {
            throw new IOException("Service control path must be private and owner-only");
        }
        return attributes;
    }

    public State state() {
        final var view = journal.readView(Set.of("service-control"));
        final var latest = view.snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("service-control"))
                .max(Comparator.comparingLong(BestieJournal.Entry::sequence))
                .orElse(null);
        if (latest == null) {
            return new State(0, "", false, "", false);
        }
        final var content = view.content().get(latest);
        if (content == null) {
            throw new BestieJournal.JournalException("revoked", "Service authority content is unavailable");
        }
        final var fields = new String(content, StandardCharsets.US_ASCII).split("\\n", -1);
        if (fields.length != 4
                || !fields[0].matches("[A-Za-z0-9_-]{1,64}")
                || !(fields[1].equals("true") || fields[1].equals("false"))
                || !fields[2].matches("[A-Za-z0-9_-]{0,64}")
                || !(fields[3].equals("true") || fields[3].equals("false"))
                || (fields[3].equals("true") && !fields[1].equals("true"))) {
            throw new IllegalStateException("Invalid service authority");
        }
        return new State(
                latest.sequence(),
                fields[0],
                Boolean.parseBoolean(fields[1]),
                fields[2],
                Boolean.parseBoolean(fields[3]));
    }

    public State publish(final String generation, final boolean fenced, final String request, final boolean closed) {
        if (!HELD.get().containsKey(home)) {
            throw new IllegalStateException("Service exclusion required");
        }
        verifyHeld();
        if (!generation.matches("[A-Za-z0-9_-]{1,64}")
                || !request.matches("[A-Za-z0-9_-]{0,64}")
                || (closed && !fenced)) {
            throw new IllegalArgumentException("Opaque bounded service identities required");
        }
        final var content =
                (generation + "\n" + fenced + "\n" + request + "\n" + closed).getBytes(StandardCharsets.US_ASCII);
        for (var attempt = 0; attempt < 32; attempt++) {
            try {
                journal.commit(
                        UUID.randomUUID().toString(),
                        journal.snapshot().revision(),
                        "service-control",
                        "home",
                        content);
                return state();
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw new IllegalStateException("Service authority busy");
    }

    /** Explicit trusted owner operation, never called by lease.close or implicit startup. */
    public void resume(final long expectedRevision, final String expectedGeneration) {
        try (final var ignored = exclusive()) {
            ignored.verify();
            final var current = state();
            if (current.revision() != expectedRevision
                    || !current.generation().equals(expectedGeneration)
                    || !current.closed()
                    || !workersKnownEmpty()
                    || !foregroundClosed()) {
                throw new IllegalStateException("Unresolved or revoked service generation");
            }
            publish(UUID.randomUUID().toString(), false, "", false);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Conservatively retained before Process.start, including ambiguous launches and direct-child exit. */
    public WorkerHandoff workerHandoff(final String attempt, final long generation) {
        return admitted(() -> {
            if (generation < 1
                    || journal.snapshot().entries().stream()
                            .anyMatch(entry -> entry.kind().equals("service-worker")
                                    && entry.entityId().equals(attempt))) {
                throw new IllegalStateException("Worker attempt identity cannot be reused");
            }
            final var content = (attempt + "\n" + generation).getBytes(StandardCharsets.US_ASCII);
            for (var retry = 0; retry < 32; retry++) {
                try {
                    final var entry = journal.commit(
                            UUID.randomUUID().toString(),
                            journal.snapshot().revision(),
                            "service-worker",
                            attempt,
                            content);
                    return new WorkerHandoff(entry);
                } catch (final BestieJournal.JournalException conflict) {
                    if (!"stale-revision".equals(conflict.code())) {
                        throw conflict;
                    }
                }
            }
            throw new IllegalStateException("Worker handoff authority busy");
        });
    }

    public boolean workersKnownEmpty() {
        final var snapshot = journal.snapshot();
        final var closures = new HashMap<String, String>();
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure"))
                .forEach(entry -> closures.put(
                        entry.entityId(),
                        new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII)));
        return snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker"))
                .allMatch(entry -> closures.getOrDefault(entry.entityId(), "")
                        .startsWith(entry.sequence() + "\n" + entry.digests().getFirst() + "\n"));
    }

    public boolean workerKnownClosed(final String attempt, final long generation) {
        final var snapshot = journal.snapshot();
        final var handoff = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker")
                        && entry.entityId().equals(attempt))
                .reduce((first, last) -> last)
                .orElse(null);
        if (handoff == null
                || !(attempt + "\n" + generation)
                        .equals(new String(
                                journal.readBlob(handoff.digests().getFirst()), StandardCharsets.US_ASCII))) {
            return false;
        }
        return snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure")
                        && entry.entityId().equals(attempt))
                .reduce((first, last) -> last)
                .map(entry -> new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII)
                        .startsWith(
                                handoff.sequence() + "\n" + handoff.digests().getFirst() + "\n"))
                .orElse(false);
    }
    /** Exact launcher-observed exit joined with cleanup. Legacy receipts deliberately remain unknown. */
    public Integer workerExitCode(final String attempt, final long generation) {
        if (!workerKnownClosed(attempt, generation)) {
            return null;
        }
        return journal.snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure")
                        && entry.entityId().equals(attempt))
                .reduce((first, last) -> last)
                .map(entry -> {
                    final var content =
                            new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII);
                    final var lines = content.split("\n", 3);
                    final var fields = lines.length == 3 ? lines[2].split("/", 4) : new String[0];
                    if (fields.length != 4
                            || !"v2".equals(fields[0])
                            || !fields[1].matches("[a-f0-9]{64}")
                            || !fields[2].matches("-?[0-9]{1,10}")
                            || !(fields[3].endsWith("/effects-resolved") || fields[3].endsWith("/effects-unknown"))) {
                        return null;
                    }
                    try {
                        return Integer.valueOf(fields[2]);
                    } catch (final NumberFormatException unknown) {
                        return null;
                    }
                })
                .orElse(null);
    }

    /** Effect certainty is separate from resource drainage and is never inferred from exit. */
    public boolean workerEffectsResolved(final String attempt, final long generation) {
        if (!workerKnownClosed(attempt, generation)) {
            return false;
        }
        return journal.snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure")
                        && entry.entityId().equals(attempt))
                .reduce((first, last) -> last)
                .map(entry -> new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII)
                        .endsWith("/effects-resolved"))
                .orElse(false);
    }

    /**
     * Capability retained only by the trusted launcher. Closure is joined under the SAME home
     * exclusion as launch/drain/resume, and references the exact durable launch intent, not a PID.
     * No reconstruction from a model result, process exit, or caller-supplied attempt is supported.
     */
    public final class WorkerHandoff {
        private final BestieJournal.Entry handoff;

        private WorkerHandoff(final BestieJournal.Entry handoff) {
            this.handoff = handoff;
        }

        public void closeVerified(final Supplier<String> verifier) {
            try (final var exclusion = exclusive()) {
                exclusion.verify();
                final var snapshot = journal.snapshot();
                final var current = snapshot.entries().stream()
                        .filter(entry -> entry.kind().equals("service-worker")
                                && entry.entityId().equals(handoff.entityId()))
                        .reduce((first, last) -> last)
                        .orElseThrow();
                if (!current.equals(handoff)) {
                    throw new IllegalStateException("Obsolete worker handoff");
                }
                if (snapshot.entries().stream()
                        .filter(entry -> entry.kind().equals("service-worker-closure")
                                && entry.entityId().equals(handoff.entityId()))
                        .anyMatch(entry -> new String(
                                        journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII)
                                .startsWith(handoff.sequence() + "\n"
                                        + handoff.digests().getFirst() + "\n"))) {
                    return;
                }
                // Verify inside exclusion: a positive observation outside the gate cannot race
                // replacement ownership. YCA scope drainage and spawned worker identity are joined.
                final var proof = Objects.requireNonNull(verifier.get(), "Task resource closure remains unknown");
                exclusion.verify();
                if (!proof.matches("[A-Za-z0-9_.:/-]{1,1024}")) {
                    throw new IllegalArgumentException("Bounded non-content closure receipt required");
                }
                final var content = (handoff.sequence() + "\n"
                                + handoff.digests().getFirst() + "\n" + proof)
                        .getBytes(StandardCharsets.US_ASCII);
                final var transaction = UUID.randomUUID().toString();
                for (var retry = 0; retry < 32; retry++) {
                    try {
                        journal.commit(
                                transaction,
                                journal.snapshot().revision(),
                                "service-worker-closure",
                                handoff.entityId(),
                                content);
                        return;
                    } catch (final BestieJournal.JournalException conflict) {
                        if (!"stale-revision".equals(conflict.code())) {
                            throw conflict;
                        }
                    }
                }
                throw new IllegalStateException("Worker closure receipt busy; handoff remains unresolved");
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    public boolean foregroundClosed() {
        final var latest = new HashMap<String, BestieJournal.Entry>();
        final var closures = new HashMap<String, BestieJournal.Entry>();
        final var snapshot = journal.snapshot();
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("foreground-closure"))
                .forEach(entry -> closures.put(entry.entityId(), entry));
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("foreground"))
                .forEach(entry -> latest.put(entry.entityId(), entry));
        return latest.values().stream().allMatch(entry -> {
            final var state = BestieConfigurationDocument.parse(
                    mapper, new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
            final var closure = closures.get(entry.entityId());
            return "closed".equals(state.get("state"))
                    && closure != null
                    && Long.toString(((Number) state.get("generation")).longValue())
                            .equals(new String(
                                    journal.readBlob(closure.digests().getFirst()), StandardCharsets.US_ASCII));
        });
    }

    /** Called after the owning verifier succeeds AND the generation's lifetime owner is released. */
    public boolean foregroundGenerationClosed(final String session, final long generation) {
        final var closure = journal.snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("foreground-closure")
                        && entry.entityId().equals(session))
                .reduce((first, last) -> last)
                .orElse(null);
        return closure != null
                && Long.toString(generation)
                        .equals(new String(journal.readBlob(closure.digests().getFirst()), StandardCharsets.US_ASCII));
    }

    /** Called after the owning verifier succeeds AND the generation's lifetime owner is released. */
    public void foregroundClosure(final String session, final long generation) {
        final var bytes = Long.toString(generation).getBytes(StandardCharsets.US_ASCII);
        final var transaction = UUID.randomUUID().toString();
        for (var retry = 0; retry < 32; retry++) {
            try {
                journal.commit(transaction, journal.snapshot().revision(), "foreground-closure", session, bytes);
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw new IllegalStateException("Foreground closure receipt busy; ownership remains unresolved");
    }

    private void verifyHeld() {
        final var hold = HELD.get().get(home);
        if (hold == null) {
            return;
        }
        try {
            if (!hold.lock.isValid()
                    || !hold.identity.equals(privatePath(hold.path, false).fileKey())) {
                throw new IOException("Revoked service exclusion inode");
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public void registerOwner(final String id, final Runnable close) {
        try (final var exclusion = exclusive()) {
            exclusion.verify();
            if (!state().fenced()) {
                final var controls = OWNERS.computeIfAbsent(home, ignored -> new ConcurrentHashMap<>());
                if (controls.containsKey(id)) {
                    throw new IllegalStateException("Foreground control already registered");
                }
                controls.put(id, new ServiceOwnerControl(this, id, close));
                return;
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot register private foreground drain control", failure);
        }
        // Drain may have committed between attach and runtime callback registration. The persisted
        // foreground generation already prevents closure; retire it without a gate/runtime lock inversion.
        close.run();
    }

    public void releaseOwner(final String id) {
        final var owners = OWNERS.get(home);
        if (owners != null) {
            final var control = owners.remove(id);
            if (control != null) {
                control.close();
            }
        }
    }

    /** Request cancellation in each generation's owning JVM; only durable verified closure is proof. */
    public void cancelLocalOwners() {
        final var fence = state();
        if (!fence.fenced() || fence.closed() || fence.request().isEmpty()) {
            throw new IllegalStateException("Foreground cancellation requires a current drain fence");
        }
        final var candidates = unresolvedForegroundOwners();
        if (candidates.isEmpty()) {
            return;
        }
        // Bounded rotating batch; an unreachable generation cannot starve unrelated owners.
        // This cursor is only fairness, never authority to clear any omitted ownership.
        final var start = Math.floorMod(ownerCursor.getAndAdd(8), candidates.size());
        for (var index = 0; index < Math.min(8, candidates.size()); index++) {
            try {
                ServiceOwnerControl.requestDrain(this, candidates.get((start + index) % candidates.size()), fence);
            } catch (final IOException | RuntimeException unconfirmed) {
                // A returned callback, EOF, process exit or missing channel cannot clear resource debt.
            }
        }
    }

    /** Current unresolved generation identity, not a PID or an endpoint filename. */
    public boolean foregroundOwnerCurrent(final String owner) {
        return unresolvedForegroundOwners().contains(owner);
    }

    private List<String> unresolvedForegroundOwners() {
        final var latest = new HashMap<String, BestieJournal.Entry>();
        journal.snapshot().entries().stream()
                .filter(entry -> entry.kind().equals("foreground"))
                .forEach(entry -> latest.put(entry.entityId(), entry));
        return latest.values().stream()
                .map(entry -> {
                    final var owner = BestieConfigurationDocument.parse(
                            mapper, new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
                    final var generation = ((Number) owner.get("generation")).longValue();
                    return foregroundGenerationClosed(entry.entityId(), generation)
                            ? null
                            : entry.entityId() + "-" + generation;
                })
                .filter(Objects::nonNull)
                .sorted()
                .toList();
    }

    public record State(long revision, String generation, boolean fenced, String request, boolean closed) {}

    public final class Lease implements AutoCloseable {
        private final Hold hold;
        private boolean closed;

        private Lease(final Hold hold) {
            this.hold = hold;
        }

        public void verify() throws IOException {
            if (closed
                    || !hold.lock.isValid()
                    || !hold.identity.equals(privatePath(hold.path, false).fileKey())) {
                throw new IOException("Revoked service exclusion inode");
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (--hold.references != 0) {
                return;
            }
            HELD.get().remove(home);
            try {
                hold.lock.close();
                hold.channel.close();
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                hold.local.lock.unlock();
                releaseLocal();
            }
        }
    }

    private static final class LocalLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int references;
    }

    private static final class Hold {
        private final LocalLock local;
        private final FileChannel channel;
        private final FileLock lock;
        private final Path path;
        private final Object identity;
        private int references = 1;

        private Hold(
                final LocalLock local,
                final FileChannel channel,
                final FileLock lock,
                final Path path,
                final Object identity) {
            this.local = local;
            this.channel = channel;
            this.lock = lock;
            this.path = path;
            this.identity = identity;
        }
    }
}
