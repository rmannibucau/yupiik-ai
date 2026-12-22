/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.HostBoot;
import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.ResourceTarget;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Boot-bound local worker death, not worker exit, cleanup, remote effect, or systemd stop evidence. */
public final class LegacyOrphanLinuxProof {
    private static final Set<String> LOCAL_FILESYSTEMS = Set.of("ext4", "xfs", "btrfs", "f2fs", "zfs");
    private static final Path MACHINE = Path.of("/etc/machine-id");
    private static final Path BOOT = Path.of("/proc/sys/kernel/random/boot_id");
    private static final Pattern NATIVE_BOOT = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");

    public HostBoot observe(final ResourceTarget target) throws IOException {
        final var status = Files.readAllLines(Path.of("/proc/self/status"));
        final var uid = status.stream()
                .filter(line -> line.startsWith("Uid:"))
                .findFirst()
                .orElseThrow(() -> new IOException("Native owner identity unavailable"))
                .substring(4)
                .strip()
                .split("\\s+");
        final var expected = Integer.toString(target.ownerUid());
        if (target.ownerUid() == 0 || uid.length != 4 || !Set.of(expected).containsAll(List.of(uid))) {
            throw new IOException("Run directly as the non-root Unix Bestie home owner");
        }
        if (!"proc".equals(Files.getFileStore(BOOT).type())
                || !"cgroup2"
                        .equals(Files.getFileStore(Path.of("/sys/fs/cgroup")).type())
                || !"systemd".equals(read(Path.of("/proc/1/comm")))
                || !LOCAL_FILESYSTEMS.contains(Files.getFileStore(target.home()).type())
                || !LOCAL_FILESYSTEMS.contains(Files.getFileStore(target.home().resolve("state/journal"))
                        .type())) {
            throw new IOException("Requires a local persistent Bestie home on a Linux systemd host with cgroup v2");
        }
        final var detect = Path.of("/usr/bin/systemd-detect-virt").toRealPath();
        rootControlled(detect);
        rootControlled(MACHINE);
        if (!Files.isRegularFile(detect, LinkOption.NOFOLLOW_LINKS)
                || !Files.isExecutable(detect)
                || !Files.isRegularFile(MACHINE, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Trusted host identity sources unavailable");
        }
        final var process = new ProcessBuilder(detect.toString()).redirectErrorStream(true);
        process.environment().clear();
        process.environment().put("LANG", "C");
        final var child = process.start();
        try (final var output = child.getInputStream();
                final var input = child.getOutputStream()) {
            input.close();
            if (!child.waitFor(3, TimeUnit.SECONDS)
                    || child.exitValue() != 1
                    || !"none".equals(new String(output.readNBytes(64), StandardCharsets.US_ASCII).strip())) {
                throw new IOException("Host boot proof requires a non-virtualized Linux host outside containers");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Host check interrupted", interrupted);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        final var nativeBoot = read(BOOT);
        if (!NATIVE_BOOT.matcher(nativeBoot).matches()) {
            throw new IOException("Native Linux boot identity unavailable");
        }
        return new HostBoot(read(MACHINE), nativeBoot.replace("-", ""));
    }

    private static String read(final Path path) throws IOException {
        try (final var stream = Files.newInputStream(path)) {
            final var bytes = stream.readNBytes(129);
            if (bytes.length > 128) {
                throw new IOException("Oversize native host identity");
            }
            return new String(bytes, StandardCharsets.US_ASCII).strip();
        }
    }

    static void rootControlled(final Path path) throws IOException {
        for (var current = path; current != null; current = current.getParent()) {
            final var attributes =
                    Files.readAttributes(current, "unix:uid,mode,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
            if (!Integer.valueOf(0).equals(attributes.get("uid"))
                    || Boolean.TRUE.equals(attributes.get("isSymbolicLink"))
                    || !(attributes.get("mode") instanceof Integer mode)
                    || (mode & 0022) != 0) {
                throw new IOException("Host identity source is not controlled by Linux root");
            }
        }
    }
}
