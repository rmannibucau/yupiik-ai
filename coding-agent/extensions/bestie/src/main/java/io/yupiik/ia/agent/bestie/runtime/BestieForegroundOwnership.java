/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Whole-runtime cross-process ownership, including idle attachment. No stale-PID termination inference. */
public final class BestieForegroundOwnership {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private final Path directory;
    private final BestieJournal journal;
    private final JsonMapper mapper;
    private final ServiceAdmissionGate gate;

    public BestieForegroundOwnership(final Path home, final BestieJournal journal, final JsonMapper mapper) {
        this.mapper = mapper;
        directory = home.resolve("state/foreground");
        this.journal = journal;
        gate = new ServiceAdmissionGate(home, journal, mapper);
    }

    public Owner attach(final String sessionId) {
        if (!ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid foreground session identity");
        }
        FileChannel channel = null;
        FileLock ownership = null;
        try (final var admission = gate.exclusive()) {
            gate.requireOpen();
            // Journal provisions and validates the owner-only state ancestors before any lock file.
            journal.snapshot();
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(
                            directory,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                } catch (final FileAlreadyExistsException raced) {
                    // The competing process must have created the same private directory.
                }
            }
            if (Files.isSymbolicLink(directory)
                    || !Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------"))) {
                throw new IllegalStateException("Unsafe foreground ownership directory");
            }
            channel = FileChannel.open(
                    directory.resolve(sessionId + ".lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            try {
                ownership = channel.tryLock();
            } catch (final OverlappingFileLockException busy) {
                throw new IllegalStateException(
                        "Foreground session is busy; attach read-only or use its owning frontend", busy);
            }
            if (ownership == null) {
                throw new IllegalStateException(
                        "Foreground session is busy; attach read-only or use its owning frontend");
            }
            final var previous = latest(sessionId);
            if (previous != null
                    && (!"closed".equals(previous.get("state"))
                            || !gate.foregroundGenerationClosed(
                                    sessionId, ((Number) previous.get("generation")).longValue()))) {
                throw new IllegalStateException(
                        "Foreground termination requires reconciliation; an unlocked file is not termination evidence");
            }
            final var generation = previous == null ? 1 : ((Number) previous.get("generation")).longValue() + 1;
            write(sessionId, generation, "idle");
            final var owner = new Owner(sessionId, generation, channel, ownership);
            channel = null;
            ownership = null;
            return owner;
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot acquire foreground session ownership", failure);
        } finally {
            try {
                if (ownership != null) {
                    ownership.close();
                }
                if (channel != null) {
                    channel.close();
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    /** Trusted backend verifier, never a boolean supplied by a UI/model or a stale metadata test. */
    @FunctionalInterface
    public interface TerminationVerifier {
        boolean allResourcesTerminated(String sessionId, long generation);

        /** Retain the actual turn/descendant resource receipts before asynchronous submission. */
        default void ownTurn(final String sessionId, final long generation, final TurnToolResources resources) {}

        /** Fence new resource admission before runtime shutdown. */
        default void retire(final String sessionId, final long generation) {}

        /** Forget only a positively drained, detached scope. Never clears durable uncertainty. */
        default void release(final String sessionId, final long generation) {}
    }

    /** Resolve only this generation's termination debt, without clearing effect or usage uncertainty. */
    public void reconcile(final String sessionId, final long generation, final TerminationVerifier verifier) {
        if (!ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid foreground session identity");
        }
        try (final var admission = gate.exclusive();
                final var channel = FileChannel.open(
                        directory.resolve(sessionId + ".lock"), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            final FileLock ownership;
            try {
                ownership = channel.tryLock();
            } catch (final OverlappingFileLockException busy) {
                throw new IllegalStateException("Foreground session still has a live owner", busy);
            }
            if (ownership == null) {
                throw new IllegalStateException("Foreground session still has a live owner");
            }
            try (ownership) {
                final var state = latest(sessionId);
                if (state == null || ((Number) state.get("generation")).longValue() != generation) {
                    throw new IllegalStateException("Foreground generation no longer needs that reconciliation");
                }
                if (!("closed".equals(state.get("state")) && gate.foregroundGenerationClosed(sessionId, generation))
                        && !verifier.allResourcesTerminated(sessionId, generation)) {
                    throw new IllegalStateException("Foreground descendants remain unconfirmed");
                }
                write(sessionId, generation, "closed");
            }
            gate.foregroundClosure(sessionId, generation);
            verifier.release(sessionId, generation);
            gate.releaseOwner(sessionId + "-" + generation);
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot reconcile foreground termination", failure);
        }
    }

    public final class Owner implements AutoCloseable {
        private final String sessionId;
        private final long generation;
        private final FileChannel channel;
        private final FileLock ownership;
        private final ReentrantLock lock = new ReentrantLock();
        private boolean active;
        private boolean closed;
        private boolean cleanupComplete;

        private Owner(
                final String sessionId, final long generation, final FileChannel channel, final FileLock ownership) {
            this.sessionId = sessionId;
            this.generation = generation;
            this.channel = channel;
            this.ownership = ownership;
        }

        public long generation() {
            return generation;
        }

        public ServiceAdmissionGate serviceGate() {
            return gate;
        }

        public ServiceAdmissionGate.Lease admission() {
            final var lease = gate.exclusive();
            try {
                gate.requireOpen();
                return lease;
            } catch (final RuntimeException failure) {
                lease.close();
                throw failure;
            }
        }

        public void onDrain(final Runnable close) {
            gate.registerOwner(sessionId + "-" + generation, close);
        }

        /** A runtime must retire and verify even an idle generation before releasing its owner. */
        public void closeVerified(final TerminationVerifier verifier) {
            lock.lock();
            try {
                if (cleanupComplete) {
                    return;
                }
                if (closed) {
                    reconcile(sessionId, generation, verifier);
                    cleanupComplete = true;
                    return;
                }
                try (final var admission = gate.exclusive()) {
                    verifier.retire(sessionId, generation);
                    final var proven = verifier.allResourcesTerminated(sessionId, generation);
                    write(sessionId, generation, proven ? "closed" : "uncertain");
                    closed = true;
                    ownership.close();
                    channel.close();
                    if (proven) {
                        gate.foregroundClosure(sessionId, generation);
                        verifier.release(sessionId, generation);
                        gate.releaseOwner(sessionId + "-" + generation);
                        cleanupComplete = true;
                    }
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                lock.unlock();
            }
        }

        public void beginTurn() {
            lock.lock();
            try (final var admission = admission()) {
                if (closed || active) {
                    throw new IllegalStateException("Foreground session is closed or already owns a turn");
                }
                write(sessionId, generation, "active");
                active = true;
            } finally {
                lock.unlock();
            }
        }

        /** A returning model request is not enough: native commands/HTTP/subagents must also be closed. */
        public void finishTurn(final TerminationVerifier verifier) {
            lock.lock();
            try {
                if (closed || !active || !verifier.allResourcesTerminated(sessionId, generation)) {
                    throw new IllegalStateException("Foreground turn termination is unconfirmed");
                }
                write(sessionId, generation, "idle");
                active = false;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (closed) {
                    return;
                }
                try {
                    write(sessionId, generation, "uncertain");
                } finally {
                    closed = true;
                    ownership.close();
                    channel.close();
                }
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                lock.unlock();
            }
        }
    }

    private Map<String, Object> latest(final String session) {
        final var entry = journal.snapshot().entries().stream()
                .filter(candidate -> candidate.kind().equals("foreground")
                        && candidate.entityId().equals(session))
                .reduce((first, last) -> last)
                .orElse(null);
        return entry == null
                ? null
                : parse(mapper, new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
    }

    private void write(final String session, final long generation, final String state) {
        final var transaction = UUID.randomUUID().toString();
        final var content = mapper.toString(Map.of("generation", generation, "state", state))
                .getBytes(StandardCharsets.UTF_8);
        for (var attempt = 0; attempt < 32; attempt++) {
            try {
                journal.commit(transaction, journal.snapshot().revision(), "foreground", session, content);
                return;
            } catch (final BestieJournal.JournalException failure) {
                if (!"stale-revision".equals(failure.code())) {
                    throw failure;
                }
            }
        }
        throw new IllegalStateException("Foreground ownership persistence is contended");
    }
}
