/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.worker.LocalWorkerContainment;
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
import java.time.DateTimeException;
import java.time.Instant;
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
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** OS exclusion orders handoffs; only journal commits publish authority. No marker is authority. */
public final class ServiceAdmissionGate {
    private static final String WORKER_PROOF = "service-worker-proof";
    private static final String WORKER_PROCESS = "service-worker-process";
    private static final String WORKER_CONTAINMENT = "service-worker-containment";
    private static final String WORKER_GRANT = "service-worker-grant";
    private static final String WORKER_SCOPE = "service-worker-scope";
    private static final String WORKER_LOCAL_DRAIN = "service-worker-local-drain";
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
    private final AtomicInteger workerRecoveryCursor = new AtomicInteger();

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
            throw new AdmissionsFenced();
        }
    }

    /** A verified closed admission gate, not a generic readiness or journal failure. */
    public static final class AdmissionsFenced extends BestieJournal.JournalException {
        private AdmissionsFenced() {
            super("not-ready", "Service admissions are durably fenced");
        }
    }

    /** A retained OS lease prevents revision-checked resume/replacement through destructive removal. */
    public Lease exclusive() {
        return acquire(false, true);
    }

    public Lease tryExclusive() {
        return acquire(true, true);
    }

    /** Non-provisioning exclusion for inspection of an existing fence. */
    public Lease tryExclusiveExisting() {
        return acquire(true, false);
    }

    private Lease acquire(final boolean nonblocking, final boolean provision) {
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
            if (provision) {
                journal.snapshot(); // provisions private ancestors through the existing journal authority
            }
            final var directory = home.resolve("state/service");
            if (provision && !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(
                        directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            privatePath(directory, true);
            final var path = directory.resolve("gate.lock");
            if (provision && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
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
        return state(view.snapshot(), view.content()::get);
    }

    public State inspectState() {
        return journal.inspect(this::state);
    }

    public State state(final BestieJournal.Inspection inspection) {
        return state(
                inspection.snapshot(),
                entry -> inspection.readBlob(entry.digests().getFirst()));
    }

    private State state(final BestieJournal.Snapshot snapshot, final Function<BestieJournal.Entry, byte[]> reader) {
        final var latest = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-control"))
                .max(Comparator.comparingLong(BestieJournal.Entry::sequence))
                .orElse(null);
        if (latest == null) {
            return new State(0, "", false, "", false);
        }
        final var content = reader.apply(latest);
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

    /** Live restoration is not offline resume: retain the verified controller's generation. */
    State restoreAdmissions(final State expected) {
        verifyHeld();
        if (!expected.fenced() || expected.closed() || !expected.equals(state()) || !restorationResourcesClosed()) {
            throw new IllegalStateException("Unresolved or revoked admission fence");
        }
        return publish(expected.generation(), false, "", false);
    }

    boolean restorationResourcesClosed() {
        verifyHeld();
        return journal.inspect(inspection -> foregroundClosed(inspection)
                && unmatchedWorkerHandoffs(inspection).isEmpty());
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
        return unmatchedWorkerHandoffs(journal.snapshot(), journal::readBlob, true)
                .isEmpty();
    }

    /** Orphan discovery and eligibility use the same validated disposition filtering as drain. */
    public List<BestieJournal.Entry> unmatchedWorkerHandoffs(final BestieJournal.Inspection inspection) {
        return unmatchedWorkerHandoffs(inspection.snapshot(), inspection::readBlob, true);
    }

    private List<BestieJournal.Entry> unmatchedWorkerHandoffs(
            final BestieJournal.Snapshot snapshot,
            final Function<String, byte[]> reader,
            final boolean administrative) {
        final var proofs = new HashMap<String, BestieJournal.Entry>();
        final var local = new HashMap<String, BestieJournal.Entry>();
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals(WORKER_PROOF))
                .forEach(entry -> proofs.put(entry.entityId(), entry));
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals(WORKER_LOCAL_DRAIN))
                .forEach(entry -> local.put(entry.entityId(), entry));
        final var closures = new HashMap<String, String>();
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker-closure"))
                .forEach(entry -> closures.put(
                        entry.entityId(),
                        new String(reader.apply(entry.digests().getFirst()), StandardCharsets.US_ASCII)));
        return snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker"))
                .filter(entry -> !closures.getOrDefault(entry.entityId(), "").startsWith(workerBinding(entry))
                        && independentProof(snapshot, entry, proofs.get(entry.entityId()), null, null, reader) == null
                        && !localDrain(snapshot, entry, local.get(entry.entityId()), null, null, reader)
                                .resourcesDrained()
                        && !(administrative && LegacyOrphanAbandonment.resolves(mapper, snapshot, reader, entry)))
                .toList();
    }

    public enum WorkerEvidenceStatus {
        HANDOFF_UNVERIFIED,
        TERMINATION_UNVERIFIED,
        VERIFIED
    }

    public record WorkerEvidence(
            WorkerEvidenceStatus status, Integer exitCode, boolean effectsResolved, String receipt) {}

    /** Independent of exit status. Process-only proof does not discharge worker/task resource debt. */
    public record WorkerLocalDrain(boolean processesDrained, boolean resourcesDrained, boolean effectsResolved) {
        private static final WorkerLocalDrain UNKNOWN = new WorkerLocalDrain(false, false, false);
    }

    public WorkerLocalDrain workerLocalDrain(
            final String run, final String boot, final String attempt, final long generation) {
        if (!workerProofIdentity(run) || !workerProofIdentity(boot) || attempt == null) {
            return WorkerLocalDrain.UNKNOWN;
        }
        final var snapshot = journal.snapshot();
        final var handoff = exactWorkerHandoff(snapshot, attempt, generation);
        return handoff == null
                ? WorkerLocalDrain.UNKNOWN
                : localDrain(
                        snapshot,
                        handoff,
                        latestWorkerRecord(snapshot, WORKER_LOCAL_DRAIN, attempt),
                        run,
                        boot,
                        journal::readBlob);
    }

    private WorkerLocalDrain localDrain(
            final BestieJournal.Snapshot snapshot,
            final BestieJournal.Entry handoff,
            final BestieJournal.Entry record,
            final String run,
            final String boot,
            final Function<String, byte[]> reader) {
        final var fields = localRecord(snapshot, handoff, record, WORKER_LOCAL_DRAIN, reader)
                .split("\n", -1);
        if (fields.length != 3
                || !workerProofIdentity(fields[0])
                || !workerProofIdentity(fields[1])
                || (run != null && !run.equals(fields[0]))
                || (boot != null && !boot.equals(fields[1]))) {
            return WorkerLocalDrain.UNKNOWN;
        }
        return switch (fields[2]) {
            case "processes-only" -> new WorkerLocalDrain(true, false, false);
            case "resources-only" -> new WorkerLocalDrain(true, true, false);
            case "resources-and-effects" -> new WorkerLocalDrain(true, true, true);
            default -> WorkerLocalDrain.UNKNOWN;
        };
    }

    private String localRecord(
            final BestieJournal.Snapshot snapshot,
            final BestieJournal.Entry handoff,
            final BestieJournal.Entry record,
            final String kind,
            final Function<String, byte[]> reader) {
        if (record == null
                || record.sequence() <= handoff.sequence()
                || !localTransaction(handoff, kind).equals(record.transactionId())) {
            return "";
        }
        final var prefix = workerBinding(handoff);
        final var content = readWorkerRecord(snapshot, record, reader);
        return content.startsWith(prefix) ? content.substring(prefix.length()) : "";
    }

    private static String localTransaction(final BestieJournal.Entry handoff, final String kind) {
        return kind + "-" + handoff.transactionId();
    }

    /** Explicit serving maintenance only. Never called by read-only observations or offline clients. */
    public void recoverLocalWorkers(final String currentBoot, final Runnable verifyController) {
        try (final var exclusion = tryExclusive()) {
            exclusion.verify();
            verifyController.run();
            final var snapshot = journal.snapshot();
            final var candidates = unmatchedWorkerHandoffs(snapshot, journal::readBlob, false);
            if (candidates.isEmpty()) {
                return;
            }
            final var start = Math.floorMod(workerRecoveryCursor.getAndAdd(8), candidates.size());
            for (var index = 0; index < Math.min(8, candidates.size()); index++) {
                final var handoff = candidates.get((start + index) % candidates.size());
                final var attempt = handoff.entityId();
                if (latestWorkerRecord(snapshot, WORKER_LOCAL_DRAIN, attempt) != null) {
                    continue;
                }
                final var containmentRecord = latestWorkerRecord(snapshot, WORKER_CONTAINMENT, attempt);
                final var containment =
                        localRecord(snapshot, handoff, containmentRecord, WORKER_CONTAINMENT, journal::readBlob);
                if (containmentRecord != null && containment.isEmpty()) {
                    continue;
                }
                final var scope = localRecord(
                        snapshot,
                        handoff,
                        latestWorkerRecord(snapshot, WORKER_SCOPE, attempt),
                        WORKER_SCOPE,
                        journal::readBlob);
                final var binding = (containment.isEmpty() ? scope : containment).split("\n", 3);
                if (binding.length != 3
                        || !workerProofIdentity(binding[0])
                        || !workerProofIdentity(binding[1])
                        || currentBoot.equals(binding[1])) {
                    continue;
                }
                final var prefix = binding[0] + "\n" + binding[1] + "\n";
                final var spawn = localRecord(
                        snapshot,
                        handoff,
                        latestWorkerRecord(snapshot, WORKER_PROCESS, attempt),
                        WORKER_PROCESS,
                        journal::readBlob);
                final var gone = spawn.startsWith(prefix)
                        && WorkerProcessIdentity.observe(spawn.substring(prefix.length()))
                                == WorkerLiveness.NOT_OBSERVED;
                final var domain = containment.startsWith(prefix) ? containment.substring(prefix.length()) : null;
                if (domain == null ? !gone : !LocalWorkerContainment.recover(home, domain, gone)) {
                    continue;
                }
                final var grant = latestWorkerRecord(snapshot, WORKER_GRANT, attempt);
                final var evidence = scope.equals(prefix + "effects-resolved")
                        ? "resources-and-effects"
                        : scope.equals(prefix + "effects-unknown")
                                        || (scope.isEmpty() && domain != null && grant == null)
                                ? "resources-only"
                                : "processes-only";
                exclusion.verify();
                verifyController.run();
                commitReceipt(
                        handoff, localTransaction(handoff, WORKER_LOCAL_DRAIN), WORKER_LOCAL_DRAIN, prefix + evidence);
                if (domain != null) {
                    LocalWorkerContainment.removeEmpty(domain);
                }
            }
        } catch (final IOException | RuntimeException unavailable) {
            // Contended gate, missing/corrupt observations, or revoked ownership never clear debt.
        }
    }

    public enum WorkerLiveness {
        LIVE,
        NOT_OBSERVED,
        UNVERIFIED
    }

    public record WorkerProcess(String scope, long pid, Instant start, String digest) {}

    /** A missing legacy record is different from an invalid or contradictory one. */
    public WorkerProcess exactWorkerProcess(
            final BestieJournal.Inspection inspection,
            final BestieJournal.Entry handoff,
            final String run,
            final String boot)
            throws IOException {
        final var snapshot = inspection.snapshot();
        final var records = snapshot.entries().stream()
                .filter(entry ->
                        entry.kind().equals(WORKER_PROCESS) && entry.entityId().equals(handoff.entityId()))
                .toList();
        if (records.isEmpty()) {
            return null;
        }
        final var record = records.getFirst();
        final var prefix = workerBinding(handoff) + run + "\n" + boot + "\n";
        final var content = readWorkerRecord(snapshot, record, inspection::readBlob);
        if (records.size() != 1
                || record.sequence() <= handoff.sequence()
                || !workerProcessTransaction(handoff).equals(record.transactionId())
                || !content.startsWith(prefix)) {
            throw new IOException("Contradictory worker spawn evidence");
        }
        final var fields = content.substring(prefix.length()).split("\n", -1);
        try {
            if (fields.length == 3
                    && WorkerProcessIdentity.SCOPE.matcher(fields[0]).matches()) {
                final var pid = Integer.parseInt(fields[1]);
                if (pid > 0) {
                    return new WorkerProcess(
                            fields[0],
                            pid,
                            Instant.parse(fields[2]),
                            record.digests().getFirst());
                }
            }
        } catch (final IllegalArgumentException | DateTimeException invalid) {
            throw new IOException("Invalid worker spawn identity", invalid);
        }
        throw new IOException("Invalid worker spawn identity");
    }

    /** OS observations are not exit, descendant/sandbox cleanup, or effect evidence. */
    private static final class WorkerProcessIdentity {
        private static final Pattern SCOPE =
                Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/pid:\\[[0-9]{1,20}]");
        private static final Path PROC = Path.of("/proc");

        private static String capture(final Process child) {
            try {
                final var scope = localWorkerScope();
                if (scope == null || !child.isAlive() || child.pid() <= 0) {
                    return null;
                }
                final var start = child.info().startInstant().orElse(null);
                return start != null && child.isAlive() ? scope + "\n" + child.pid() + "\n" + start : null;
            } catch (final SecurityException | UnsupportedOperationException unavailable) {
                return null;
            }
        }

        private static WorkerLiveness observe(final String identity) {
            final var fields = identity.split("\n", -1);
            if (fields.length != 3
                    || !SCOPE.matcher(fields[0]).matches()
                    || !Objects.equals(fields[0], localWorkerScope())) {
                return WorkerLiveness.UNVERIFIED;
            }
            try {
                final var pid = Integer.parseInt(fields[1]);
                if (pid <= 0) {
                    return WorkerLiveness.UNVERIFIED;
                }
                final var start = Instant.parse(fields[2]);
                final var handle = ProcessHandle.of(pid).orElse(null);
                if (handle == null) {
                    return WorkerLiveness.NOT_OBSERVED;
                }
                final var observedStart = handle.info().startInstant().orElse(null);
                if (observedStart == null) {
                    return WorkerLiveness.UNVERIFIED;
                }
                return start.equals(observedStart) && handle.isAlive()
                        ? WorkerLiveness.LIVE
                        : WorkerLiveness.NOT_OBSERVED;
            } catch (final IllegalArgumentException
                    | DateTimeException
                    | SecurityException
                    | UnsupportedOperationException unavailable) {
                return WorkerLiveness.UNVERIFIED;
            }
        }

        private static String scope() {
            try {
                // Refuse to mix the Java PID view with a procfs mounted for another PID namespace.
                if (!Files.readSymbolicLink(PROC.resolve("self"))
                        .toString()
                        .equals(Long.toString(ProcessHandle.current().pid()))) {
                    return null;
                }
                final var scope = Files.readString(PROC.resolve("sys/kernel/random/boot_id"))
                                .strip() + "/" + Files.readSymbolicLink(PROC.resolve("self/ns/pid"));
                return SCOPE.matcher(scope).matches() ? scope : null;
            } catch (final IOException | SecurityException | UnsupportedOperationException unavailable) {
                return null;
            }
        }
    }

    static String localWorkerScope() {
        return WorkerProcessIdentity.scope();
    }

    /** A fresh read-only observation, never a substitute for workerEvidence. */
    public WorkerLiveness workerLiveness(
            final String run, final String boot, final String attempt, final long generation) {
        final var snapshot = journal.snapshot();
        final var handoff = exactWorkerHandoff(snapshot, attempt, generation);
        if (handoff == null) {
            return WorkerLiveness.UNVERIFIED;
        }
        final var identity = latestWorkerRecord(snapshot, WORKER_PROCESS, attempt);
        if (identity == null
                || identity.sequence() <= handoff.sequence()
                || !workerProcessTransaction(handoff).equals(identity.transactionId())) {
            return WorkerLiveness.UNVERIFIED;
        }
        final var prefix = workerBinding(handoff) + run + "\n" + boot + "\n";
        final var content = readWorkerRecord(snapshot, identity, journal::readBlob);
        return content.startsWith(prefix)
                ? WorkerProcessIdentity.observe(content.substring(prefix.length()))
                : WorkerLiveness.UNVERIFIED;
    }

    /** A durable launch-side observation, or an exact qualified closure from an earlier version. */
    public WorkerEvidence workerEvidence(
            final String run, final String boot, final String attempt, final long generation) {
        final var snapshot = journal.snapshot();
        final var handoff = exactWorkerHandoff(snapshot, attempt, generation);
        if (handoff == null) {
            return new WorkerEvidence(WorkerEvidenceStatus.HANDOFF_UNVERIFIED, null, false, null);
        }
        final var proof = independentProof(
                snapshot, handoff, latestWorkerRecord(snapshot, WORKER_PROOF, attempt), run, boot, journal::readBlob);
        if (proof != null) {
            return proof;
        }
        final var closure = latestWorkerRecord(snapshot, "service-worker-closure", attempt);
        final var content = readWorkerRecord(snapshot, closure, journal::readBlob);
        final var prefix = workerBinding(handoff);
        final var qualified = closure != null && closure.sequence() > handoff.sequence() && content.startsWith(prefix)
                ? qualifiedEvidence(content.substring(prefix.length()), closure)
                : null;
        return qualified != null
                ? qualified
                : new WorkerEvidence(WorkerEvidenceStatus.TERMINATION_UNVERIFIED, null, false, null);
    }

    private BestieJournal.Entry exactWorkerHandoff(
            final BestieJournal.Snapshot snapshot, final String attempt, final long generation) {
        final var attempts = snapshot.entries().stream()
                .filter(entry -> "service-worker".equals(entry.kind()) && attempt.equals(entry.entityId()))
                .toList();
        return attempts.size() == 1
                        && readWorkerRecord(snapshot, attempts.getFirst(), journal::readBlob)
                                .equals(attempt + "\n" + generation)
                ? attempts.getFirst()
                : null;
    }

    private static String workerProcessTransaction(final BestieJournal.Entry handoff) {
        return WORKER_PROCESS + "-" + handoff.transactionId();
    }

    private static BestieJournal.Entry latestWorkerRecord(
            final BestieJournal.Snapshot snapshot, final String kind, final String attempt) {
        return snapshot.entries().stream()
                .filter(entry -> kind.equals(entry.kind()) && attempt.equals(entry.entityId()))
                .reduce((first, last) -> last)
                .orElse(null);
    }

    private WorkerEvidence independentProof(
            final BestieJournal.Snapshot snapshot,
            final BestieJournal.Entry handoff,
            final BestieJournal.Entry proof,
            final String run,
            final String boot,
            final Function<String, byte[]> reader) {
        if (proof == null
                || proof.sequence() <= handoff.sequence()
                || !proof.transactionId().equals(WORKER_PROOF + "-" + handoff.transactionId())) {
            return null;
        }
        final var prefix = workerBinding(handoff);
        final var content = readWorkerRecord(snapshot, proof, reader);
        if (!content.startsWith(prefix)) {
            return null;
        }
        final var fields = content.substring(prefix.length()).split("\n", -1);
        if (fields.length != 3
                || !workerProofIdentity(fields[0])
                || !workerProofIdentity(fields[1])
                || (run != null && !run.equals(fields[0]))
                || (boot != null && !boot.equals(fields[1]))) {
            return null;
        }
        return qualifiedEvidence(fields[2], proof);
    }

    private String readWorkerRecord(
            final BestieJournal.Snapshot snapshot,
            final BestieJournal.Entry entry,
            final Function<String, byte[]> reader) {
        if (entry == null
                || entry.operation() != BestieJournal.Operation.PUT
                || entry.digests().size() != 1
                || snapshot.exclusions().contains(entry.digests().getFirst())) {
            return "";
        }
        return new String(reader.apply(entry.digests().getFirst()), StandardCharsets.US_ASCII);
    }

    private static String workerBinding(final BestieJournal.Entry handoff) {
        return handoff.sequence() + "\n" + handoff.digests().getFirst() + "\n";
    }

    private static boolean workerProofIdentity(final String identity) {
        return identity != null && identity.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static WorkerEvidence qualifiedEvidence(final String receipt, final BestieJournal.Entry entry) {
        final var fields = receipt.split("/", 4);
        if (fields.length != 4
                || !"v2".equals(fields[0])
                || !fields[1].matches("[a-f0-9]{64}")
                || !fields[2].matches("-?[0-9]{1,10}")
                || !fields[3].matches("[A-Za-z0-9_.:/-]{1,256}/effects-(resolved|unknown)")) {
            return null;
        }
        try {
            return new WorkerEvidence(
                    WorkerEvidenceStatus.VERIFIED,
                    Integer.valueOf(fields[2]),
                    fields[3].endsWith("/effects-resolved"),
                    entry.kind() + ":" + entry.sequence() + ":"
                            + entry.digests().getFirst());
        } catch (final NumberFormatException invalid) {
            return null;
        }
    }

    /** A launch-side non-start receipt frees execution capacity, not accounting or effect claims. */
    public boolean workerNeverStarted(
            final String run, final String boot, final String attempt, final long generation) {
        if (!workerProofIdentity(run) || !workerProofIdentity(boot)) {
            return false;
        }
        final var snapshot = journal.snapshot();
        final var handoff = exactWorkerHandoff(snapshot, attempt, generation);
        if (handoff == null) {
            return false;
        }
        final var closure = latestWorkerRecord(snapshot, "service-worker-closure", attempt);
        return closure != null
                && closure.sequence() > handoff.sequence()
                && readWorkerRecord(snapshot, closure, journal::readBlob)
                        .equals(workerBinding(handoff) + neverStartedReceipt(run, boot));
    }

    private static String neverStartedReceipt(final String run, final String boot) {
        if (!workerProofIdentity(run) || !workerProofIdentity(boot)) {
            throw new IllegalArgumentException("Exact worker launch identity required");
        }
        return "never-started/" + run + "/" + boot;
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
        return localDrain(
                                snapshot,
                                handoff,
                                latestWorkerRecord(snapshot, WORKER_LOCAL_DRAIN, attempt),
                                null,
                                null,
                                journal::readBlob)
                        .resourcesDrained()
                || snapshot.entries().stream()
                        .filter(entry -> entry.kind().equals("service-worker-closure")
                                && entry.entityId().equals(attempt))
                        .reduce((first, last) -> last)
                        .map(entry -> new String(
                                        journal.readBlob(entry.digests().getFirst()), StandardCharsets.US_ASCII)
                                .startsWith(handoff.sequence() + "\n"
                                        + handoff.digests().getFirst() + "\n"))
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
        final var snapshot = journal.snapshot();
        final var handoff = exactWorkerHandoff(snapshot, attempt, generation);
        if (handoff != null
                && localDrain(
                                snapshot,
                                handoff,
                                latestWorkerRecord(snapshot, WORKER_LOCAL_DRAIN, attempt),
                                null,
                                null,
                                journal::readBlob)
                        .effectsResolved()) {
            return true;
        }
        return snapshot.entries().stream()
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

        public void bindContainment(final String run, final String boot, final String binding) {
            if (!HELD.get().containsKey(home)) {
                throw new IllegalStateException("Exact worker launch admission required");
            }
            requireOpen();
            writeLocal(WORKER_CONTAINMENT, run, boot, binding);
        }

        /** Must commit before an allowed registration is written to the worker. */
        public void recordGrant(final String run, final String boot, final Runnable verifyController) {
            recordLocal(WORKER_GRANT, run, boot, "granted", verifyController);
        }

        /** Called only for an authenticated runtime scope closure (not for an exit or controller reply). */
        public void recordScope(
                final String run, final String boot, final boolean effects, final Runnable verifyController) {
            recordLocal(WORKER_SCOPE, run, boot, effects ? "effects-resolved" : "effects-unknown", verifyController);
        }

        public void recordProcessDrain(final String run, final String boot, final Runnable verifyController) {
            recordLocal(WORKER_LOCAL_DRAIN, run, boot, "processes-only", verifyController);
        }

        private void recordLocal(
                final String kind,
                final String run,
                final String boot,
                final String value,
                final Runnable verifyController) {
            try (final var exclusion = exclusive()) {
                exclusion.verify();
                verifyController.run();
                writeLocal(kind, run, boot, value);
            } catch (final IOException revoked) {
                throw new UncheckedIOException(revoked);
            }
        }

        private void writeLocal(final String kind, final String run, final String boot, final String value) {
            if (!workerProofIdentity(run) || !workerProofIdentity(boot)) {
                throw new IllegalArgumentException("Exact worker launch identity required");
            }
            commitReceipt(handoff, localTransaction(handoff, kind), kind, run + "\n" + boot + "\n" + value);
        }

        /** Direct child only, under the retained launch admission and before delivering authority. */
        public void observeSpawn(final String run, final String boot, final Process child) {
            if (!HELD.get().containsKey(home) || !workerProofIdentity(run) || !workerProofIdentity(boot)) {
                throw new IllegalStateException("Exact worker launch admission required");
            }
            requireOpen();
            final var identity = WorkerProcessIdentity.capture(child);
            if (identity != null) {
                commitReceipt(
                        handoff,
                        workerProcessTransaction(handoff),
                        WORKER_PROCESS,
                        run + "\n" + boot + "\n" + identity);
            }
        }

        /** Only the retained launcher capability can attest that start never created a process. */
        public void closeNeverStarted(final String run, final String boot) {
            closeVerified(() -> neverStartedReceipt(run, boot));
        }

        public void closeVerified(final Supplier<String> verifier) {
            closeVerified(null, null, verifier);
        }

        /** Persist a restart-readable observation before projecting ordinary worker closure. */
        public void closeVerified(final String run, final String boot, final Supplier<String> verifier) {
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
                if (run != null || boot != null) {
                    if (!workerProofIdentity(run)
                            || !workerProofIdentity(boot)
                            || qualifiedEvidence(proof, handoff) == null) {
                        throw new IllegalArgumentException("Exact worker termination evidence required");
                    }
                    commitReceipt(
                            handoff,
                            WORKER_PROOF + "-" + handoff.transactionId(),
                            WORKER_PROOF,
                            run + "\n" + boot + "\n" + proof);
                }
                commitReceipt(handoff, UUID.randomUUID().toString(), "service-worker-closure", proof);
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    public boolean foregroundClosed() {
        return foregroundClosed(journal.snapshot(), journal::readBlob);
    }

    public boolean foregroundClosed(final BestieJournal.Inspection inspection) {
        return foregroundClosed(inspection.snapshot(), inspection::readBlob);
    }

    private boolean foregroundClosed(final BestieJournal.Snapshot snapshot, final Function<String, byte[]> reader) {
        final var latest = new HashMap<String, BestieJournal.Entry>();
        final var closures = new HashMap<String, BestieJournal.Entry>();
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("foreground-closure"))
                .forEach(entry -> closures.put(entry.entityId(), entry));
        snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("foreground"))
                .forEach(entry -> latest.put(entry.entityId(), entry));
        return latest.values().stream().allMatch(entry -> {
            final var state = BestieConfigurationDocument.parse(
                    mapper, new String(reader.apply(entry.digests().getFirst()), StandardCharsets.UTF_8));
            final var closure = closures.get(entry.entityId());
            return "closed".equals(state.get("state"))
                    && closure != null
                    && Long.toString(((Number) state.get("generation")).longValue())
                            .equals(new String(reader.apply(closure.digests().getFirst()), StandardCharsets.US_ASCII));
        });
    }

    private void commitReceipt(
            final BestieJournal.Entry handoff, final String transaction, final String kind, final String proof) {
        final var content = (workerBinding(handoff) + proof).getBytes(StandardCharsets.US_ASCII);
        for (var retry = 0; retry < 32; retry++) {
            try {
                journal.commit(transaction, journal.snapshot().revision(), kind, handoff.entityId(), content);
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw new IllegalStateException("Worker receipt busy; handoff remains unresolved");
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
