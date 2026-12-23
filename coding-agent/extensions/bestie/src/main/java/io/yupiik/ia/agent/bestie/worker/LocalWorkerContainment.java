/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Optional Linux cgroup v2 containment. It proves member-process drain, not task or effect closure. */
public final class LocalWorkerContainment {
    private static final Path MOUNT = Path.of("/sys/fs/cgroup");
    private static final Path PROC = Path.of("/proc");
    private static final Path BOOT = PROC.resolve("sys/kernel/random/boot_id");
    private static final Path MACHINE = Path.of("/etc/machine-id");
    private static final Set<String> LOCAL_FILESYSTEMS = Set.of("ext4", "xfs", "btrfs", "f2fs", "zfs");
    private static final String NAME = "bestie-worker-[a-f0-9-]{36}";
    private final Path shell;
    private final String binding;

    private LocalWorkerContainment(final Path shell, final String binding) {
        this.shell = shell;
        this.binding = binding;
    }

    static LocalWorkerContainment create(final Path home) {
        Path created = null;
        try {
            final var shell = Path.of("/bin/sh").toRealPath();
            if (!rootControlled(shell) || !Files.isExecutable(shell)) {
                return null;
            }
            final var group = read(PROC.resolve("self/cgroup"), 4096).strip();
            if (!group.startsWith("0::/") || group.contains("\n")) {
                return null;
            }
            final var parent = MOUNT.resolve(group.substring(4));
            if (!nativeGroup(parent)
                    || !Files.isWritable(parent.resolve("cgroup.procs"))
                    || read(parent.resolve("cgroup.procs"), 65536)
                            .lines()
                            .noneMatch(Long.toString(ProcessHandle.current().pid())::equals)) {
                return null;
            }
            created = Files.createDirectory(parent.resolve("bestie-worker-" + UUID.randomUUID()));
            if (!Files.isWritable(created.resolve("cgroup.kill"))
                    || !Files.isWritable(created.resolve("cgroup.procs"))
                    || !empty(created)) {
                return null;
            }
            final var value = boot() + "\n" + namespace() + "\n" + machine(home) + "\n" + MOUNT.relativize(created)
                    + "\n" + inode(created);
            if (parse(value) == null) {
                return null;
            }
            final var result = new LocalWorkerContainment(shell, value);
            created = null;
            return result;
        } catch (final IOException | RuntimeException unavailable) {
            return null;
        } finally {
            if (created != null) {
                try {
                    Files.delete(created);
                } catch (final IOException | RuntimeException ignored) {
                    // This cgroup was never handed to a process.
                }
            }
        }
    }

    String binding() {
        return binding;
    }

    List<String> command(final List<String> worker) {
        final var domain = Objects.requireNonNull(parse(binding));
        final var argv = new ArrayList<>(List.of(
                shell.toString(),
                "-c",
                // Only shell builtins before joining; exec retains PID and the private launch pipe.
                "printf '%s\\n' \"$$\" > \"$1\" || exit 125; shift; exec \"$@\"",
                "bestie-worker",
                domain.path().resolve("cgroup.procs").toString()));
        argv.addAll(worker);
        return argv;
    }

    boolean drain() {
        return drain(null, binding);
    }

    public static boolean recover(final Path home, final String binding, final boolean starterGone) {
        final var domain = parse(binding);
        if (domain == null) {
            return false;
        }
        try {
            if (!domain.boot().equals(boot())) {
                return drain(home, binding);
            }
            // Until the starter is gone it might still be between fork and self-migration.
            return drain(null, binding) && starterGone;
        } catch (final IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /** One bounded probe, optionally signaling the exact same-boot subtree. A successful signal is not proof. */
    private static boolean drain(final Path home, final String binding) {
        final var domain = parse(binding);
        if (domain == null) {
            return false;
        }
        try {
            if (!domain.boot().equals(boot())) {
                return home != null
                        && !"-".equals(domain.machine())
                        && domain.machine().equals(machine(home));
            }
            if (!current(domain)) {
                return false;
            }
            if (!empty(domain.path())) {
                Files.writeString(
                        domain.path().resolve("cgroup.kill"),
                        "1\n",
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
            }
            return empty(domain.path()) && current(domain);
        } catch (final IOException | RuntimeException unavailable) {
            return false;
        }
    }

    void removeEmpty() {
        removeEmpty(binding);
    }

    public static void removeEmpty(final String binding) {
        final var domain = parse(binding);
        try {
            if (domain != null && domain.boot().equals(boot()) && current(domain) && empty(domain.path())) {
                Files.delete(domain.path());
            }
        } catch (final IOException | RuntimeException ignored) {
            // This is housekeeping after durable proof; failed removal never manufactures proof.
        }
    }

    private static boolean current(final Domain domain) throws IOException {
        return domain.namespace().equals(namespace())
                && nativeGroup(domain.path())
                && domain.inode().equals(inode(domain.path()));
    }

    private static boolean empty(final Path path) throws IOException {
        final var status = read(path.resolve("cgroup.events"), 4096)
                .lines()
                .filter(line -> line.startsWith("populated "))
                .toList();
        if (status.equals(List.of("populated 0"))) {
            return true;
        }
        if (status.equals(List.of("populated 1"))) {
            return false;
        }
        throw new IOException("Unverified cgroup population");
    }

    private static boolean nativeGroup(final Path path) throws IOException {
        return path.startsWith(MOUNT)
                && path.equals(path.toRealPath())
                && "cgroup2".equals(Files.getFileStore(path).type());
    }

    private static String inode(final Path path) throws IOException {
        final var attrs = Files.readAttributes(path, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS);
        return Long.toUnsignedString((Long) attrs.get("dev")) + ":" + Long.toUnsignedString((Long) attrs.get("ino"));
    }

    private static String boot() throws IOException {
        if (!"proc".equals(Files.getFileStore(BOOT).type())) {
            throw new IOException("Native boot unavailable");
        }
        final var id = read(BOOT, 128).strip();
        if (!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new IOException("Invalid native boot identity");
        }
        return id;
    }

    private static String namespace() throws IOException {
        return Files.readSymbolicLink(PROC.resolve("self/ns/cgroup")).toString();
    }

    private static String machine(final Path home) throws IOException {
        // A boot change from a different host (e.g. a shared home) does not attest to old process death.
        if (!LOCAL_FILESYSTEMS.contains(Files.getFileStore(home).type())
                || !LOCAL_FILESYSTEMS.contains(
                        Files.getFileStore(home.resolve("state/journal")).type())
                || !rootControlled(MACHINE)) {
            return "-";
        }
        final var id = read(MACHINE, 128).strip();
        return id.matches("[a-f0-9]{32}") && !id.equals("0".repeat(32)) ? id : "-";
    }

    private static boolean rootControlled(final Path path) throws IOException {
        for (var current = path; current != null; current = current.getParent()) {
            final var attrs = Files.readAttributes(current, "unix:uid,mode,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
            if (!Integer.valueOf(0).equals(attrs.get("uid"))
                    || Boolean.TRUE.equals(attrs.get("isSymbolicLink"))
                    || !(attrs.get("mode") instanceof Integer mode)
                    || (mode & 0022) != 0) {
                return false;
            }
        }
        return true;
    }

    private static String read(final Path path, final int limit) throws IOException {
        try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final var bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new IOException("Oversize kernel identity or observation");
            }
            return new String(bytes, StandardCharsets.US_ASCII);
        }
    }

    private static Domain parse(final String binding) {
        final var fields = binding.split("\n", -1);
        if (fields.length != 5
                || !fields[0].matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !fields[1].matches("cgroup:\\[[0-9]{1,20}]")
                || !fields[2].matches("-|[a-f0-9]{32}")
                || !fields[3].matches("[A-Za-z0-9_@.:%/-]{1,2048}")
                || !fields[4].matches("[0-9]{1,20}:[0-9]{1,20}")) {
            return null;
        }
        final var path = MOUNT.resolve(fields[3]);
        return !path.equals(path.normalize())
                        || !path.startsWith(MOUNT)
                        || !path.getFileName().toString().matches(NAME)
                ? null
                : new Domain(fields[0], fields[1], fields[2], path, fields[4]);
    }

    private record Domain(String boot, String namespace, String machine, Path path, String inode) {}
}
