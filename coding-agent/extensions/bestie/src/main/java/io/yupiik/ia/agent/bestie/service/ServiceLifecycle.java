/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/** Explicit local-owner composition. Construction and inspect never access the service manager. */
public final class ServiceLifecycle {
    private static final String UNIT = "bestie.service";
    // Bound memory use while coordinating independent instances before acquiring their OS lock.
    private static final ReentrantLock[] WRITERS =
            IntStream.range(0, 64).mapToObj(ignored -> new ReentrantLock()).toArray(ReentrantLock[]::new);
    private final Path directory;
    private final Path home;
    private final ServiceInstaller renderer;
    private final CommandRunner runner;
    private final DrainController drain;
    private final HealthProbe health;
    private final Consumer<Inspection> observer;
    private final Runnable resumeAdmissions;

    public ServiceLifecycle(
            final Path userUnitDirectory,
            final Path bestieHome,
            final ServiceInstaller renderer,
            final CommandRunner runner,
            final DrainController drain,
            final HealthProbe health) {
        this(userUnitDirectory, bestieHome, renderer, runner, drain, health, ignored -> {});
    }

    public ServiceLifecycle(
            final Path userUnitDirectory,
            final Path bestieHome,
            final ServiceInstaller renderer,
            final CommandRunner runner,
            final DrainController drain,
            final HealthProbe health,
            final Consumer<Inspection> observer) {
        this(userUnitDirectory, bestieHome, renderer, runner, drain, health, observer, () -> {
            throw new IllegalStateException("No trusted service admission authority configured");
        });
    }

    public ServiceLifecycle(
            final Path userUnitDirectory,
            final Path bestieHome,
            final ServiceInstaller renderer,
            final CommandRunner runner,
            final DrainController drain,
            final HealthProbe health,
            final Consumer<Inspection> observer,
            final Runnable resumeAdmissions) {
        this.directory = safe(userUnitDirectory);
        this.home = safe(bestieHome);
        this.renderer = Objects.requireNonNull(renderer);
        this.runner = Objects.requireNonNull(runner);
        this.drain = Objects.requireNonNull(drain);
        this.health = Objects.requireNonNull(health);
        this.observer = Objects.requireNonNull(observer);
        this.resumeAdmissions = Objects.requireNonNull(resumeAdmissions);
    }

    /** Pure preview; legacy optional learning timers remain renderable but are not installable here. */
    public ServiceInstaller.Bundle preview(final ServiceInstaller.Request request) {
        if (!home.equals(request.bestieHome()) || request.learningIntervalSeconds() != null) {
            throw new IllegalArgumentException("Lifecycle installs one coordinator for the composed Bestie home only");
        }
        return renderer.generate(request);
    }

    /** No manager queries, filesystem writes, lifecycle locks, readiness assertions or activation. */
    public Inspection inspect() throws IOException {
        return observed(localInspection());
    }

    private Inspection localInspection() throws IOException {
        safe(directory);
        safe(home);
        final var installed = owned();
        return new Inspection(installed, "unknown", "unknown", new Health(false, true, "not probed"));
    }

    public Inspection status() throws IOException {
        final var local = localInspection();
        if (!local.installed()) {
            return observed(local);
        }
        final var enabled = runner.run(List.of("systemctl", "--user", "is-enabled", UNIT));
        final var active = runner.run(List.of("systemctl", "--user", "is-active", UNIT));
        return observed(new Inspection(
                true, state(enabled, "enabled", "disabled"), state(active, "active", "inactive"), health.observe()));
    }

    private Inspection observed(final Inspection inspection) {
        try {
            observer.accept(inspection);
        } catch (final RuntimeException unavailable) {
            // Passive observation cannot change an explicit lifecycle result or cleanup semantics.
        }
        return inspection;
    }

    public void install(final ServiceInstaller.Request request, final boolean replaceOwned) throws IOException {
        final var text = preview(request).files().get(UNIT);
        mutate(() -> {
            final var installed = owned();
            if (installed && !replaceOwned) {
                throw new IOException("Owned installation exists; explicit replacement required");
            }
            final var old = installed ? Files.readString(unit()) : null;
            final var oldManifest = installed ? Files.readString(manifest()) : null;
            if (installed) {
                // Keep a private, immutable recovery copy even when subsequent validation/reload fails.
                backup(old);
            }
            final var staging = Files.createTempDirectory(metadata(), "verify-");
            try {
                Files.writeString(staging.resolve(UNIT), text);
                checked(List.of(
                        "systemd-analyze",
                        "--user",
                        "verify",
                        staging.resolve(UNIT).toString()));
                try {
                    atomic(unit(), text);
                    atomic(manifest(), identity(text));
                    checked(List.of("systemctl", "--user", "daemon-reload"));
                } catch (final IOException | RuntimeException failure) {
                    try {
                        restore(old, oldManifest);
                        checked(List.of("systemctl", "--user", "daemon-reload"));
                    } catch (final IOException | RuntimeException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                }
            } finally {
                Files.deleteIfExists(staging.resolve(UNIT));
                Files.deleteIfExists(staging);
            }
        });
    }

    /** Enable does not start. Start is a separate explicit activation with an actual health observation. */
    public void enable() throws IOException {
        mutate(() -> {
            requireOwned();
            checked(List.of("systemctl", "--user", "enable", UNIT));
        });
    }

    public void disable() throws IOException {
        mutate(() -> {
            requireOwned();
            checked(List.of("systemctl", "--user", "disable", UNIT));
        });
    }

    public Health start() throws IOException {
        mutate(() -> {
            requireOwned();
            checked(List.of("systemctl", "--user", "start", UNIT));
        });
        // An unhealthy result does NOT mean the manager start was rolled back or workers are absent.
        return Objects.requireNonNull(health.observe());
    }

    public void stop() throws IOException {
        shutdown(false);
    }

    /** Explicitly reopen a verified closed fence; never starts the service. */
    public void resume() throws IOException {
        mutate(() -> {
            requireOwned();
            final var active = runner.run(List.of("systemctl", "--user", "is-active", UNIT));
            if (active == null
                    || active.exitCode() != 3
                    || !"inactive".equals(active.output().strip())) {
                throw new IOException("Service admissions can only be resumed while the owned unit is inactive");
            }
            resumeAdmissions.run();
        });
    }

    public void remove() throws IOException {
        shutdown(true);
    }

    private void shutdown(final boolean remove) throws IOException {
        mutate(() -> {
            requireOwned();
            // This lease must fence all admission paths, persist shutdown, drain/cancel and retain
            // unresolved ownership independently of coordinator/systemd lifetime. Never infer from status.
            try (final var lease = drain.stopAdmissionsAndDrain(home)) {
                confirmed(lease);
                checked(List.of("systemctl", "--user", "stop", UNIT));
                confirmed(lease);
                if (remove) {
                    checked(List.of("systemctl", "--user", "disable", UNIT));
                    confirmed(lease);
                    requireOwned();
                    final var old = Files.readString(unit());
                    final var oldManifest = Files.readString(manifest());
                    backup(old);
                    // Ownership checks and the fsynced backup can perform I/O. Revalidate the
                    // authoritative fence at the destructive boundary, not only after disable.
                    confirmed(lease);
                    try {
                        Files.delete(unit());
                        Files.delete(manifest());
                        syncDirectory(directory);
                        syncDirectory(metadata());
                        checked(List.of("systemctl", "--user", "daemon-reload"));
                    } catch (final IOException | RuntimeException failure) {
                        try {
                            restore(old, oldManifest);
                            checked(List.of("systemctl", "--user", "daemon-reload"));
                        } catch (final IOException | RuntimeException rollback) {
                            failure.addSuppressed(rollback);
                        }
                        throw failure;
                    }
                }
            }
        });
    }

    private void confirmed(final DrainLease lease) throws IOException {
        if (lease == null) {
            throw new IOException("No trusted drain lease; ownership retained");
        }
        final var evidence = lease.currentEvidence();
        if (evidence == null
                || !evidence.admissionsFenced()
                || !evidence.transitionsPersisted()
                || !evidence.workersDrained()
                || !evidence.descendantsDrained()
                || !evidence.foregroundResourcesDrained()
                || !evidence.ownershipResolved()) {
            throw new IOException("Uncertain drain; retain unit, data, workspaces and unresolved ownership");
        }
    }

    private void mutate(final Operation operation) throws IOException {
        final var writer = WRITERS[Math.floorMod(directory.hashCode(), WRITERS.length)];
        try {
            writer.lockInterruptibly();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the service lifecycle writer", interrupted);
        }
        try {
            if (writer.getHoldCount() != 1) {
                throw new IOException("Reentrant service lifecycle mutation is unsupported");
            }
            mutateLocked(operation);
        } finally {
            writer.unlock();
        }
    }

    private void mutateLocked(final Operation operation) throws IOException {
        safe(directory);
        safe(home);
        Files.createDirectories(
                directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var owner = directory
                .getFileSystem()
                .getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!Files.getOwner(directory).equals(owner) || !Files.getOwner(home).equals(owner)) {
            throw new IOException("Unit directory and Bestie home must belong to the current local owner");
        }
        final var permissions = Files.getPosixFilePermissions(directory);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("Unit directory must not be writable by other users");
        }
        safe(metadata());
        if (!Files.exists(metadata(), LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(
                    metadata(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        if (!Files.getOwner(metadata()).equals(owner)
                || !Files.getPosixFilePermissions(metadata()).equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Lifecycle metadata must be a private owner directory");
        }
        final var lock = safe(metadata().resolve("lock"));
        try (final var channel = FileChannel.open(
                        lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                final var ignored = channel.lock()) {
            operation.run();
        }
    }

    private boolean owned() throws IOException {
        safe(unit());
        safe(manifest());
        final var unitExists = Files.exists(unit(), LinkOption.NOFOLLOW_LINKS);
        final var manifestExists = Files.exists(manifest(), LinkOption.NOFOLLOW_LINKS);
        if (!unitExists && !manifestExists) {
            return false;
        }
        if (!unitExists
                || !manifestExists
                || !Files.isRegularFile(unit(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(manifest(), LinkOption.NOFOLLOW_LINKS)
                || !Files.readString(manifest()).equals(identity(Files.readString(unit())))) {
            throw new IOException("Unowned, modified or incomplete installation; refusing replacement/removal");
        }
        return true;
    }

    private void requireOwned() throws IOException {
        if (!owned()) {
            throw new IOException("Bestie service is not installed");
        }
    }

    private String identity(final String text) {
        return identity(home, directory, text);
    }

    static String observedOwnedUnit(final Path home, final Path fragment) throws IOException {
        final var unit = safe(fragment);
        final var directory = unit.getParent();
        if (directory == null || !UNIT.equals(unit.getFileName().toString())) {
            throw new IOException("Loaded Bestie unit is not an owned installation");
        }
        final var metadata = directory.resolve(".bestie-service");
        ServiceAdmissionGate.privatePath(metadata, true);
        final var manifest = metadata.resolve("manifest");
        if (!ServiceAdmissionGate.privatePath(unit, false).isRegularFile()
                || !ServiceAdmissionGate.privatePath(manifest, false).isRegularFile()
                || Files.size(unit) > 65536
                || Files.size(manifest) > 16384) {
            throw new IOException("Loaded Bestie unit is not an owned installation");
        }
        final var expected = identity(home, directory, Files.readString(unit));
        if (!expected.equals(Files.readString(manifest))) {
            throw new IOException("Loaded Bestie unit does not match the owned installation for this home");
        }
        return expected.lines().skip(3).findFirst().orElseThrow();
    }

    private static String identity(final Path home, final Path directory, final String text) {
        try {
            return "bestie-user-service-v1\n" + home + "\n" + directory + "\n"
                    + HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))
                    + "\n";
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void restore(final String old, final String oldManifest) throws IOException {
        if (old == null) {
            Files.deleteIfExists(unit());
            Files.deleteIfExists(manifest());
            syncDirectory(directory);
            syncDirectory(metadata());
        } else {
            atomic(unit(), old);
            atomic(manifest(), oldManifest);
        }
    }

    private void atomic(final Path destination, final String content) throws IOException {
        safe(destination);
        final var temporary = Files.createTempFile(
                destination.getParent(),
                ".bestie-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            writeAndForce(temporary, content);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(destination.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void backup(final String content) throws IOException {
        final var destination = metadata().resolve("backup-" + UUID.randomUUID());
        Files.createFile(
                destination, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        writeAndForce(destination, content);
        syncDirectory(metadata());
    }

    private void writeAndForce(final Path destination, final String content) throws IOException {
        try (final var channel = FileChannel.open(
                destination,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS)) {
            final var bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
    }

    private void syncDirectory(final Path path) throws IOException {
        try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private void checked(final List<String> argv) throws IOException {
        final var result = runner.run(argv);
        if (result == null || result.exitCode() != 0) {
            // Do not echo arbitrary manager output (possibly credentials) into errors.
            throw new IOException("Service command failed: " + argv.getFirst());
        }
    }

    private String state(final CommandResult result, final String yes, final String no) {
        if (result == null) {
            return "unknown";
        }
        final var value = result.output().strip();
        if (value.equals(yes) && result.exitCode() == 0) {
            return yes;
        }
        if (value.equals(no) && (result.exitCode() == 0 || result.exitCode() == (no.equals("inactive") ? 3 : 1))) {
            return no;
        }
        return "unknown";
    }

    private Path unit() {
        return directory.resolve(UNIT);
    }

    private Path metadata() {
        return directory.resolve(".bestie-service");
    }

    private Path manifest() {
        return metadata().resolve("manifest");
    }

    private static Path safe(final Path path) {
        if (path == null
                || !path.isAbsolute()
                || !path.equals(path.normalize())
                || path.toString().codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Service paths must be absolute, normalized and control-free");
        }
        for (var current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Service paths must not contain symlinks");
            }
        }
        return path;
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws IOException;
    }

    /** Parent supplies a bounded argv-only executor; no shell, sudo, implicit retries or activation. */
    @FunctionalInterface
    public interface CommandRunner {
        CommandResult run(List<String> argv) throws IOException;
    }

    public record CommandResult(int exitCode, String output) {}

    @FunctionalInterface
    public interface HealthProbe {
        Health observe() throws IOException;
    }

    public record Health(boolean ready, boolean degraded, String detail) {}

    public record Inspection(boolean installed, String enabled, String active, Health coordinator) {}

    @FunctionalInterface
    public interface DrainController {
        DrainLease stopAdmissionsAndDrain(Path home) throws IOException;
    }

    /**
     * Evidence must be fresh and bound to an exclusive live/durable owner fence, not journal statuses,
     * stale PIDs, terminal runs, or systemd inactive. close must NEVER reopen admissions or discard
     * uncertain ownership. Parent explicitly resumes admission only through the normal owner lifecycle.
     * The fence must remain held across the caller's destructive operation, not merely during the
     * evidence query. A successful query alone does not close a check-to-delete race.
     */
    public interface DrainLease extends AutoCloseable {
        DrainEvidence currentEvidence() throws IOException;

        @Override
        void close() throws IOException;
    }

    public record DrainEvidence(
            boolean admissionsFenced,
            boolean transitionsPersisted,
            boolean workersDrained,
            boolean descendantsDrained,
            boolean foregroundResourcesDrained,
            boolean ownershipResolved) {}
}
