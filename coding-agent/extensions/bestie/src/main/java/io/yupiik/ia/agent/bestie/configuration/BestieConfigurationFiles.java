/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.hash;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.read;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.rejectSymlink;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Durable, roll-forward two-file publication. The intent contains hashes, never file contents. */
final class BestieConfigurationFiles {
    static final ReentrantLock LOCAL = new ReentrantLock();
    private static final Pattern IDENTITY = Pattern.compile("[0-9a-f]{64}|absent");
    private final BestieProductProfile profile;
    private final Path lock;
    private final Path intent;
    private final Path baseStage;
    private final Path overlayStage;

    BestieConfigurationFiles(final BestieProductProfile profile) {
        this.profile = profile;
        lock = profile.home().resolve("configuration.lock");
        intent = profile.home().resolve(".configuration-pair.intent");
        baseStage = profile.home().resolve(".configuration-pair.base");
        overlayStage = profile.home().resolve(".configuration-pair.overlay");
    }

    boolean ownsBase() {
        // The implicit YCA base is configuration.json outside the Bestie home. Only an explicit
        // yca.configuration.json pointing to this dedicated file opts in to paired writes.
        return profile.baseConfiguration().equals(profile.home().resolve("base-configuration.json"))
                && profile.overlay().equals(profile.home().resolve("configuration.json"));
    }

    BestieConfigurationService.Documents readPair() {
        if (LOCAL.isHeldByCurrentThread()) {
            return unlocked();
        }
        LOCAL.lock();
        try {
            rejectSymlink(lock);
            if (!Files.exists(lock, NOFOLLOW_LINKS)) {
                final var pair = unlocked();
                if (!Files.exists(lock, NOFOLLOW_LINKS)) {
                    // A pristine home stays pristine. A writer must create the stable lock before publication.
                    if (Files.exists(intent, NOFOLLOW_LINKS)) {
                        throw new IllegalStateException("Configuration recovery lock is missing");
                    }
                    return pair;
                }
            }
            try (final var channel = FileChannel.open(lock, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                    final var lease = channel.lock()) {
                recover();
                return unlocked();
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot read Bestie configuration pair", failure);
        } finally {
            LOCAL.unlock();
        }
    }

    BestieConfigurationService.Documents unlocked() {
        if (ownsBase()) {
            checkOwnedBase();
        }
        return new BestieConfigurationService.Documents(read(profile.baseConfiguration()), read(profile.overlay()));
    }

    private void checkOwnedBase() {
        final var base = profile.baseConfiguration();
        rejectSymlink(base);
        if (!Files.exists(base, NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (!Files.isRegularFile(base, NOFOLLOW_LINKS)
                    || !Files.getOwner(base, NOFOLLOW_LINKS).equals(Files.getOwner(profile.home(), NOFOLLOW_LINKS))
                    || !Integer.valueOf(1).equals(Files.getAttribute(base, "unix:nlink", NOFOLLOW_LINKS))) {
                throw new IllegalArgumentException("Bestie-owned base must be an unlinked, owner-owned regular file");
            }
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot verify Bestie-owned base", failure);
        }
    }

    void publish(final BestieConfigurationService.Documents before, final BestieConfigurationService.Documents after)
            throws IOException {
        final var baseChanged = !Objects.equals(before.base(), after.base());
        final var overlayChanged = !Objects.equals(before.overlay(), after.overlay());
        if (!baseChanged && !overlayChanged) {
            if (!before.equals(unlocked())) {
                throw new IllegalStateException("Configuration changed during save");
            }
            return;
        }
        if (baseChanged && !ownsBase()) {
            throw new IllegalArgumentException("Inherited base configuration is read-only");
        }
        if (!ownsBase()) {
            atomicWrite(profile.overlay(), after.overlay(), before);
            forceDirectory();
            return;
        }
        if (baseChanged) {
            atomicWrite(baseStage, after.base(), null);
        }
        if (overlayChanged) {
            atomicWrite(overlayStage, after.overlay(), null);
        }
        forceDirectory();
        atomicWrite(
                intent,
                identity(before.base())
                        + '\n'
                        + identity(after.base())
                        + '\n'
                        + identity(before.overlay())
                        + '\n'
                        + identity(after.overlay())
                        + '\n',
                before);
        forceDirectory();
        recover();
    }

    void recover() throws IOException {
        rejectSymlink(intent);
        if (!Files.exists(intent, NOFOLLOW_LINKS)) {
            return;
        }
        if (!ownsBase()) {
            throw new IllegalStateException("Pending configuration recovery requires the Bestie-owned base profile");
        }
        if (!ServiceAdmissionGate.privatePath(intent, false).isRegularFile()) {
            throw new IllegalStateException("Invalid configuration recovery intent");
        }
        final var lines = read(intent).split("\n");
        if (lines.length != 4) {
            throw new IllegalStateException("Invalid configuration recovery intent");
        }
        for (final var line : lines) {
            if (!IDENTITY.matcher(line).matches()) {
                throw new IllegalStateException("Invalid configuration recovery identity");
            }
        }
        final var actual = unlocked();
        // Verify both sides and their staged data before replacing either target. Never overwrite an external edit.
        final var basePending = pending(actual.base(), lines[0], lines[1], baseStage);
        final var overlayPending = pending(actual.overlay(), lines[2], lines[3], overlayStage);
        // Retain staged data until the target directory changes are durable too.
        if (basePending != null) {
            atomicWrite(profile.baseConfiguration(), basePending, actual);
        }
        if (overlayPending != null) {
            atomicWrite(
                    profile.overlay(),
                    overlayPending,
                    new BestieConfigurationService.Documents(
                            basePending == null ? actual.base() : basePending, actual.overlay()));
        }
        forceDirectory();
        Files.delete(intent);
        forceDirectory();
        Files.deleteIfExists(baseStage);
        Files.deleteIfExists(overlayStage);
    }

    private String pending(final String actual, final String before, final String after, final Path stage)
            throws IOException {
        final var observed = identity(actual);
        if (observed.equals(after)) {
            return null;
        }
        if (!observed.equals(before)) {
            throw new IllegalStateException("External edit conflicts with pending Bestie configuration recovery");
        }
        if (!ServiceAdmissionGate.privatePath(stage, false).isRegularFile()) {
            throw new IllegalStateException("Invalid staged Bestie configuration");
        }
        final var staged = read(stage);
        if (staged == null || !after.equals(identity(staged))) {
            throw new IllegalStateException("Invalid staged Bestie configuration");
        }
        return staged;
    }

    private void atomicWrite(final Path target, final String text, final BestieConfigurationService.Documents before)
            throws IOException {
        final var temporary = Files.createTempFile(
                profile.home(),
                ".configuration-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (final var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                final var bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) {
                    output.write(bytes);
                }
                output.force(true);
            }
            if (before != null && !before.equals(unlocked())) {
                throw new IllegalStateException("Configuration changed during save");
            }
            replace(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void replace(final Path source, final Path target) throws IOException {
        rejectSymlink(target);
        Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING);
    }

    private void forceDirectory() throws IOException {
        try (final var directory = FileChannel.open(profile.home(), StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    static String identity(final String text) {
        return text == null ? "absent" : hash(text);
    }
}
