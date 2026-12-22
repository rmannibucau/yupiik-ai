/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import io.yupiik.ia.agent.bestie.coordinator.LegacyOrphanAbandonment.ResourceTarget;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate.WorkerProcess;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Observes the current owned user-unit, not historical containment or resource cleanup. */
public final class OwnerOrphanLinuxProof {
    private static final Path PROC = Path.of("/proc");
    private static final Path CGROUP = Path.of("/sys/fs/cgroup");
    private static final Pattern INVOCATION = Pattern.compile("[a-f0-9]{32}");
    private static final Set<String> PROPERTIES = Set.of(
            "Id",
            "LoadState",
            "ActiveState",
            "SubState",
            "MainPID",
            "ControlGroup",
            "InvocationID",
            "FragmentPath",
            "DropInPaths",
            "NeedDaemonReload",
            "Delegate",
            "Job");

    public String observe(final ResourceTarget target, final WorkerProcess process) throws IOException {
        final var host = new LegacyOrphanLinuxProof().observe(target);
        final var pid = ProcessHandle.current().pid();
        final var invocation = System.getenv("INVOCATION_ID");
        final var scope = ServiceAdmissionGate.localWorkerScope();
        if (scope == null
                || !scope.substring(0, 36).replace("-", "").equals(host.bootId())
                || invocation == null
                || !INVOCATION.matcher(invocation).matches()
                || invocation.equals("0".repeat(32))) {
            throw new IOException("Native boot, PID namespace or controller unit invocation is unavailable");
        }
        verifyMounts();
        final var before = unit(target.ownerUid());
        final var group = ownedControllerGroup(before, pid, invocation, target.ownerUid());
        final var fragment = Path.of(before.get("FragmentPath"));
        final var manifest = ServiceLifecycle.observedOwnedUnit(target.home(), fragment);
        final var cgroup = CGROUP.resolve(group.substring(1));
        if (!"cgroup2".equals(Files.getFileStore(cgroup).type())) {
            throw new IOException("Owned unit is not on the native cgroup v2 mount");
        }
        final var first = controllerOnly(cgroup, pid);
        verifyWorker(target, process, scope);
        // The helper itself is a child in this unit; collect and reap it before the second cgroup sample.
        if (!before.equals(unit(target.ownerUid()))
                || !scope.equals(ServiceAdmissionGate.localWorkerScope())
                || !group.equals(ownGroup())
                || !manifest.equals(ServiceLifecycle.observedOwnedUnit(target.home(), fragment))) {
            throw new IOException("Owned unit or controller namespace changed during cleanup observation");
        }
        verifyWorker(target, process, scope);
        if (!first.equals(controllerOnly(cgroup, pid))) {
            throw new IOException("Owned unit cgroup changed during cleanup observation");
        }
        return "linux-owned-unit/" + host.machineId() + "/" + host.bootId() + "/"
                + scope.substring(scope.indexOf('[') + 1, scope.length() - 1) + "/" + pid + "/" + first + "/"
                + invocation + "/" + manifest + "/" + (process == null ? "no-spawn-record" : process.digest());
    }

    private static void verifyMounts() throws IOException {
        // Reject subtree/bind or PID-hiding mount views rather than interpreting an invisible PID as gone.
        var proc = 0;
        var cgroup = 0;
        for (final var line : Files.readAllLines(PROC.resolve("self/mountinfo"))) {
            final var fields = line.split(" ");
            if (fields.length < 10 || !("/proc".equals(fields[4]) || "/sys/fs/cgroup".equals(fields[4]))) {
                continue;
            }
            final var separator = List.of(fields).indexOf("-");
            if (!"/".equals(fields[3]) || separator < 6 || separator + 3 >= fields.length) {
                throw new IOException("Untrusted procfs or cgroup mount view");
            }
            if ("/proc".equals(fields[4])
                    && "proc".equals(fields[separator + 1])
                    && !fields[5].contains("hidepid=")
                    && !fields[separator + 3].contains("hidepid=")) {
                proc++;
            } else if ("/sys/fs/cgroup".equals(fields[4]) && "cgroup2".equals(fields[separator + 1])) {
                cgroup++;
            } else {
                throw new IOException("Untrusted procfs or cgroup mount view");
            }
        }
        if (proc != 1 || cgroup != 1) {
            throw new IOException("Unambiguous native procfs and cgroup v2 mounts required");
        }
    }

    private static String ownedControllerGroup(
            final Map<String, String> unit, final long pid, final String invocation, final int uid) throws IOException {
        final var group = unit.get("ControlGroup");
        final var path = Path.of(group);
        final var parent = Path.of("/user.slice/user-" + uid + ".slice/user@" + uid + ".service");
        if (!"bestie.service".equals(unit.get("Id"))
                || !"loaded".equals(unit.get("LoadState"))
                || !"active".equals(unit.get("ActiveState"))
                || !"running".equals(unit.get("SubState"))
                || !Long.toString(pid).equals(unit.get("MainPID"))
                || !invocation.equals(unit.get("InvocationID"))
                || !unit.get("DropInPaths").isEmpty()
                || !"no".equals(unit.get("NeedDaemonReload"))
                || !"no".equals(unit.get("Delegate"))
                || !Set.of("", "0").contains(unit.get("Job"))
                || !group.equals(path.normalize().toString())
                || !path.startsWith(parent)
                || !"bestie.service".equals(path.getFileName().toString())
                || !group.equals(ownGroup())) {
            throw new IOException("Current controller is not the stable main process of the owned Bestie user unit");
        }
        return group;
    }

    private static String ownGroup() throws IOException {
        final var lines = Files.readAllLines(PROC.resolve("self/cgroup"));
        if (lines.size() != 1 || !lines.getFirst().startsWith("0::/")) {
            throw new IOException("Controller cgroup namespace is not verifiable");
        }
        return lines.getFirst().substring(3);
    }

    static String controllerOnly(final Path cgroup, final long pid) throws IOException {
        final var before = identity(cgroup);
        try (final var children = Files.newDirectoryStream(cgroup)) {
            for (final var child : children) {
                final var attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) {
                    throw new IOException("Owned unit cgroup has a subgroup or unexpected entry");
                }
            }
        }
        if (!Long.toString(pid)
                        .equals(boundedRead(cgroup.resolve("cgroup.procs")).strip())
                || !"domain".equals(boundedRead(cgroup.resolve("cgroup.type")).strip())
                || !before.equals(identity(cgroup))) {
            throw new IOException("Owned unit cgroup is unstable or not occupied solely by the current controller");
        }
        return before;
    }

    private static String identity(final Path cgroup) throws IOException {
        final var attrs = Files.readAttributes(cgroup, "unix:dev,ino,isDirectory", LinkOption.NOFOLLOW_LINKS);
        if (!Boolean.TRUE.equals(attrs.get("isDirectory"))
                || !(attrs.get("dev") instanceof Long device)
                || !(attrs.get("ino") instanceof Long inode)) {
            throw new IOException("Stable owned unit cgroup identity unavailable");
        }
        return Long.toUnsignedString(device) + "/" + Long.toUnsignedString(inode);
    }

    private static void verifyWorker(final ResourceTarget target, final WorkerProcess process, final String scope)
            throws IOException {
        final var run = target.run();
        if (process != null && !scope.equals(process.scope())) {
            throw new IOException("Recorded worker boot or PID namespace does not match the controller");
        }
        final var registered = run.pid() > 0;
        final var start = run.processStart();
        if (registered != (start != null && !start.isBlank())) {
            throw new IOException("Incomplete registered worker identity");
        }
        if (registered) {
            final var registeredStart = Instant.parse(start);
            if (process != null && (run.pid() != process.pid() || !registeredStart.equals(process.start()))) {
                throw new IOException("Worker registration contradicts the recorded spawn identity");
            }
            // Without a spawn scope, never interpret PID reuse as disproof of liveness.
            rejectLive(run.pid(), registeredStart, process != null);
        } else if (process != null) {
            rejectLive(process.pid(), process.start(), true);
        }
    }

    private static void rejectLive(final long pid, final Instant start, final boolean scoped) throws IOException {
        try {
            Files.readAttributes(
                    PROC.resolve(Long.toString(pid)), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (final NoSuchFileException absent) {
            return; // A veto check only; absence is never the objective corroboration.
        }
        final var observed =
                ProcessHandle.of(pid).flatMap(handle -> handle.info().startInstant());
        if (!scoped || observed.isEmpty() || start.equals(observed.get())) {
            throw new IOException("Recorded worker process is live or its identity cannot be disproved");
        }
    }

    private static Map<String, String> unit(final int uid) throws IOException {
        final var executable = Path.of("/usr/bin/systemctl").toRealPath();
        LegacyOrphanLinuxProof.rootControlled(executable);
        final var runtime = Path.of("/run/user/" + uid);
        ServiceAdmissionGate.privatePath(runtime, true);
        final var bus = runtime.resolve("bus");
        final var attrs = Files.readAttributes(bus, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
        if (!Objects.equals(uid, attrs.get("uid"))
                || !(attrs.get("mode") instanceof Integer mode)
                || (mode & 0170000) != 0140000) {
            throw new IOException("Native owner systemd bus unavailable");
        }
        final var argv = new ArrayList<>(List.of(executable.toString(), "--user", "--no-pager", "--all", "show"));
        PROPERTIES.stream().sorted().map(property -> "--property=" + property).forEach(argv::add);
        argv.add("bestie.service");
        final var builder = new ProcessBuilder(argv).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "LANG",
                        "C",
                        "XDG_RUNTIME_DIR",
                        runtime.toString(),
                        "DBUS_SESSION_BUS_ADDRESS",
                        "unix:path=" + bus));
        final var child = builder.start();
        try (final var input = child.getInputStream();
                final var output = child.getOutputStream()) {
            output.close();
            if (!child.waitFor(2, TimeUnit.SECONDS) || child.exitValue() != 0) {
                throw new IOException("Could not observe the owned Bestie user unit");
            }
            final var bytes = input.readNBytes(8193);
            final var properties = new HashMap<String, String>();
            for (final var line :
                    new String(bytes, StandardCharsets.UTF_8).lines().toList()) {
                final var split = line.indexOf('=');
                if (split < 1 || properties.putIfAbsent(line.substring(0, split), line.substring(split + 1)) != null) {
                    throw new IOException("Invalid systemd unit observation");
                }
            }
            if (bytes.length > 8192 || !properties.keySet().equals(PROPERTIES)) {
                throw new IOException("Incomplete systemd unit observation");
            }
            return properties;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Systemd unit observation interrupted", interrupted);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    private static String boundedRead(final Path path) throws IOException {
        try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final var bytes = input.readNBytes(4097);
            if (bytes.length > 4096) {
                throw new IOException("Unbounded cgroup observation");
            }
            return new String(bytes, StandardCharsets.US_ASCII);
        }
    }
}
