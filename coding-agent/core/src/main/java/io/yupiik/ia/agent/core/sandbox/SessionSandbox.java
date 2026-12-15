/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.ia.agent.core.configuration.PermissionMode;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixSocketBridgeConfiguration;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Session-owned policy, grants, process and egress lifetime; no ambient/thread-local policy. */
public final class SessionSandbox implements Sandbox {
    private final boolean enabled;
    private final TaskSandboxPolicy task;
    private final List<SandboxCredentialGrant> controllerCredentials;
    private final SandboxCredentialResolver controllerCredentialResolver;
    private boolean controllerCommandAttempted;
    private final SandboxConfiguration configuration;
    private final Set<SessionSandbox> children = ConcurrentHashMap.newKeySet();
    private volatile Set<SessionSandbox> ownerChildren;
    private final Set<Path> childScratchReservations = ConcurrentHashMap.newKeySet();
    private final Set<AutoCloseable> resources = ConcurrentHashMap.newKeySet();
    private volatile boolean revoked;
    private volatile boolean resourceCloseFailed;
    // Proxy close currently requests shutdown but does not expose a positive tunnel-drain receipt.
    private boolean commandEgressAttempted;
    private final SandboxPaths paths;
    private final Path scratch;
    private final boolean ownedScratch;
    private final Path control;
    private final Path project;
    private final Path workdir;
    private final PermissionService permissions;
    private final String helperExecutable;
    private final boolean experimentalMacOs;
    private final SandboxEnvironmentConfiguration environment;
    private final List<SandboxUnixSocketBridgeConfiguration> socketBridges;
    private final List<String> domains;
    private final List<Path> reads = new ArrayList<>();
    private final List<Path> writes = new ArrayList<>();
    private final List<String> network = new ArrayList<>();
    private final List<Path> onceReads = new ArrayList<>();
    private final List<Path> onceWrites = new ArrayList<>();
    private final List<String> onceNetwork = new ArrayList<>();
    private final Set<Command> commands = ConcurrentHashMap.newKeySet();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition networkApprovalCompleted = lock.newCondition();
    private final Set<NetworkApproval> pendingNetworkApprovals = new HashSet<>();
    private LinuxSandbox linux;
    private boolean closed;
    private long generation;

    public SessionSandbox(
            final SandboxConfiguration configuration,
            final Path workdir,
            final Path projectDir,
            final PermissionService permissions,
            final Path tempDir) {
        this(configuration, workdir, projectDir, permissions, tempDir, null, false);
    }

    /** Allocates ordinary session scratch; only the returned owner (not its approval views) removes it. */
    public static SessionSandbox forSession(
            final SandboxConfiguration configuration,
            final Path configuredWorkdir,
            final Path projectDir,
            final PermissionService permissions,
            final String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        final var base = tempDirFor(configuredWorkdir);
        final Path allocated;
        try {
            // The shared base is never exposed as ${tempdir}. Reject symlinked ancestors before
            // creating anything, and require private, user-owned allocation directories.
            for (var ancestor = base; ancestor != null; ancestor = ancestor.getParent()) {
                if (Files.isSymbolicLink(ancestor)) {
                    throw new IOException("Symlink in sandbox scratch base: " + ancestor);
                }
            }
            secureDirectory(base.getParent());
            secureDirectory(base);
            allocated = Files.createTempDirectory(
                    base,
                    "session-" + identityId(sessionId) + "-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (final IOException error) {
            throw new IllegalStateException("Cannot allocate private session scratch", error);
        }
        try {
            return new SessionSandbox(configuration, configuredWorkdir, projectDir, permissions, allocated, null, true);
        } catch (final RuntimeException | Error failure) {
            deletePrivateTree(allocated);
            throw failure;
        }
    }

    /** Mandatory headless boundary. The supplied root must already contain profile-specific defaults and owner denies. */
    public SessionSandbox(
            final SandboxConfiguration root, final PermissionService permissions, final TaskSandboxPolicy task) {
        this(
                new SandboxPolicyResolver().resolve(root, task),
                task.taskDirectory(),
                task.workspace(),
                permissions,
                task.scratch(),
                task,
                false);
    }

    private SessionSandbox(
            final SandboxConfiguration configuration,
            final Path workdir,
            final Path projectDir,
            final PermissionService permissions,
            final Path tempDir,
            final TaskSandboxPolicy task,
            final boolean ownedScratch) {
        this(
                configuration,
                workdir,
                projectDir,
                permissions,
                tempDir,
                task,
                ownedScratch,
                List.of(),
                SandboxCredentialResolver.DENY);
    }

    /** A single controller launch, not a credential-bearing worker policy. Takes ownership of fresh scope scratch. */
    public static SessionSandbox forControllerCommand(
            final SandboxConfiguration root,
            final PermissionService permissions,
            final TaskSandboxPolicy task,
            final List<SandboxCredentialGrant> credentials,
            final SandboxCredentialResolver resolver) {
        final var grants = List.copyOf(credentials);
        if (!"Linux".equals(System.getProperty("os.name"))
                || !root.enabled()
                || task.mode() != io.yupiik.ia.agent.core.configuration.AgentMode.BUILD
                || !task.tools().isEmpty()
                || !task.credentials().isEmpty()
                || task.git() != null
                || task.repositoryControl()
                || grants.isEmpty()
                || grants.size() > 32
                || grants.stream().anyMatch(grant -> grant.exactArgv() == null)
                || grants.stream().map(grant -> grant.exactArgv()).distinct().count() != 1
                || grants.stream().map(grant -> grant.reference()).distinct().count() != grants.size()
                || grants.stream().map(grant -> grant.environment()).distinct().count() != grants.size()) {
            throw new SecurityException("Controller command requires an exact Linux credential binding");
        }
        return new SessionSandbox(
                new SandboxPolicyResolver().resolve(root, task),
                task.taskDirectory(),
                task.workspace(),
                permissions,
                task.scratch(),
                task,
                true,
                grants,
                Objects.requireNonNull(resolver));
    }

    private SessionSandbox(
            final SandboxConfiguration configuration,
            final Path workdir,
            final Path projectDir,
            final PermissionService permissions,
            final Path tempDir,
            final TaskSandboxPolicy task,
            final boolean ownedScratch,
            final List<SandboxCredentialGrant> controllerCredentials,
            final SandboxCredentialResolver controllerCredentialResolver) {
        Objects.requireNonNull(configuration, "sandbox configuration");
        this.configuration = configuration;
        this.task = task;
        this.controllerCredentials = controllerCredentials;
        this.controllerCredentialResolver = controllerCredentialResolver;
        this.ownedScratch = ownedScratch;
        if (task != null) {
            validateRepository();
        }
        this.permissions = Objects.requireNonNull(permissions, "permissions");
        if (task != null) {
            permissions.constrain(new ExecutionConstraints(task.scopeId(), task.mode(), task.tools()));
        }
        this.project = projectDir;
        this.workdir = workdir.toAbsolutePath().normalize();
        enabled = configuration.enabled();
        helperExecutable = Objects.requireNonNull(configuration.helper().executable(), "helper.executable");
        experimentalMacOs = configuration.macOs().experimental();
        environment = Objects.requireNonNull(configuration.environment(), "environment");
        socketBridges = task != null && task.git() != null
                ? List.of(task.git().bridge())
                : List.copyOf(configuration.unix().socketBridges());
        scratch = Objects.requireNonNull(tempDir, "tempDir").toAbsolutePath().normalize();
        final var fs = configuration.filesystem();
        paths = new SandboxPaths(
                fs.allowRead(), fs.allowWrite(), fs.denyRead(), fs.denyWrite(), workdir, projectDir, scratch);
        if (enabled) {
            paths.exposureRoots(true).forEach(this::rejectUnsafeWriteRoot);
        }
        domains = configuration.network().allowedDomains();
        // Validate destinations at construction, before accepting a user turn.
        new SandboxDestinations(domains);
        try {
            if (enabled) {
                if (!Files.exists(scratch.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(
                            scratch.getParent(),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                }
                if (Files.isSymbolicLink(scratch.getParent())
                        || !Files.isDirectory(scratch.getParent(), LinkOption.NOFOLLOW_LINKS)
                        || !Files.getOwner(scratch.getParent())
                                .equals(Files.getOwner(Path.of(System.getProperty("user.home"))))
                        || Files.getPosixFilePermissions(scratch.getParent())
                                .contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) {
                    throw new IOException("Unsafe sandbox scratch parent: " + scratch.getParent());
                }
                secureDirectory(scratch);
                control = Files.createTempDirectory(
                        scratch.getParent(),
                        "yca-sandbox-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                control = null;
            }
        } catch (final IOException error) {
            throw new IllegalStateException("Cannot initialize private sandbox directories", error);
        }
    }

    @Override
    public boolean enabled() {
        return enabled(permissions);
    }

    private boolean enabled(final PermissionService approvalPermissions) {
        // A borrowed view may narrow, but must never widen, its owner's boundary.
        return task != null
                || enabled
                        && (permissions.permissionMode() != PermissionMode.FULL_YOLO
                                || approvalPermissions.permissionMode() != PermissionMode.FULL_YOLO);
    }

    @Override
    public Path tempDir() {
        return scratch;
    }

    @Override
    public void requireRead(final Path path) {
        requirePath(path, false, permissions);
    }

    @Override
    public void requireWrite(final Path path) {
        requirePath(path, true, permissions);
    }

    private void requirePath(final Path path, final boolean write, final PermissionService approvalPermissions) {
        final long requestedGeneration;
        lock.lock();
        try {
            ensureOpen();
            if (!enabled(approvalPermissions)) {
                return;
            }
            requestedGeneration = generation;
            rejectHardDeny(path, write);
            final var canonical = SandboxPaths.canonical(path);
            if (paths.allowed(path, write)
                    || granted(canonical, write ? writes : reads)
                    || (!write && granted(canonical, writes))) {
                return;
            }
        } finally {
            lock.unlock();
        }
        final var result =
                approve("filesystem", path.toAbsolutePath().normalize().toString(), write, approvalPermissions);
        if (result == ApprovalGate.Result.ALLOW_SESSION) {
            addPath(path, write, false, requestedGeneration);
        } else {
            checkGeneration(requestedGeneration);
        }
        // ONCE authorizes this operation only, not the next tool or a subsequent shell launch.
    }

    @Override
    public void requireNetwork(final URI uri) {
        requireNetwork(uri, permissions);
    }

    private void requireNetwork(final URI uri, final PermissionService approvalPermissions) {
        final long requestedGeneration;
        final String domain;
        lock.lock();
        try {
            ensureOpen();
            if (!enabled(approvalPermissions)) {
                return;
            }
            if (task != null && !new SandboxDestinations(domains).allows(uri)) {
                throw denied("network-ceiling", uri.toString());
            }
            requestedGeneration = generation;
            domain = SandboxDestinations.host(uri) + ":" + SandboxDestinations.port(uri);
        } finally {
            lock.unlock();
        }
        // DNS and user interaction must not hold the lock needed to revoke a session.
        try {
            new SandboxDestinations(List.of(domain)).resolve(uri);
        } catch (final IOException error) {
            throw new SecurityException("Sandbox destination resolution failed", error);
        }
        lock.lock();
        try {
            final var pending = new NetworkApproval(domain, requestedGeneration);
            while (true) {
                checkGeneration(requestedGeneration);
                if (new SandboxDestinations(combinedDomains(false)).allows(uri)) {
                    return;
                }
                final var rules = onceNetwork.iterator();
                while (rules.hasNext()) {
                    final var rule = rules.next();
                    if (new SandboxDestinations(List.of(rule)).allows(uri)) {
                        rules.remove();
                        return;
                    }
                }
                if (pendingNetworkApprovals.add(pending)) {
                    break;
                }
                try {
                    networkApprovalCompleted.await();
                } catch (final InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new SecurityException("Sandbox network approval interrupted", error);
                }
            }
        } finally {
            lock.unlock();
        }
        try {
            final var result = approve("network", domain, false, approvalPermissions);
            lock.lock();
            try {
                checkGeneration(requestedGeneration);
                if (result == ApprovalGate.Result.ALLOW_SESSION) {
                    network.add(domain);
                }
                // ALLOW_ONCE authorizes only this operation, not any waiting callers.
            } finally {
                lock.unlock();
            }
        } finally {
            lock.lock();
            try {
                pendingNetworkApprovals.remove(new NetworkApproval(domain, requestedGeneration));
                networkApprovalCompleted.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private record NetworkApproval(String domain, long generation) {}

    @Override
    public void request(final String kind, final String target, final boolean write) {
        request(kind, target, write, permissions);
    }

    private void request(
            final String kind, final String target, final boolean write, final PermissionService approvalPermissions) {
        if (!List.of("filesystem", "network", "revoke").contains(kind)) {
            throw new IllegalArgumentException("Sandbox access kind must be filesystem, network or revoke");
        }
        if (!enabled(approvalPermissions)) {
            return;
        }
        if ("revoke".equals(kind)) {
            revoke();
            return;
        }
        if (task != null) {
            throw denied("approval-required", kind + ": " + target);
        }
        final var requestedGeneration = currentGeneration();
        if ("filesystem".equals(kind)) {
            final var path = (Path.of(target).isAbsolute() ? Path.of(target) : project.resolve(target)).normalize();
            lock.lock();
            try {
                checkGeneration(requestedGeneration);
                rejectHardDeny(path, write);
                final var canonical = SandboxPaths.canonical(path);
                if (granted(canonical, write ? writes : reads) || (!write && granted(canonical, writes))) {
                    return;
                }
            } finally {
                lock.unlock();
            }
            final var result = approve(kind, path.toString(), write, approvalPermissions);
            addPath(path, write, result == ApprovalGate.Result.ALLOW_ONCE, requestedGeneration);
        } else if ("network".equals(kind)) {
            final var domain = SandboxDestinations.normalizeRule(target);
            lock.lock();
            try {
                checkGeneration(requestedGeneration);
                if (network.stream()
                        .anyMatch(rule ->
                                rule.equals(domain) || (rule.startsWith("*.") && domain.endsWith(rule.substring(1))))) {
                    return;
                }
            } finally {
                lock.unlock();
            }
            final var result = approve(kind, domain, false, approvalPermissions);
            lock.lock();
            try {
                ensureOpen();
                if (generation != requestedGeneration) {
                    throw new SecurityException("Sandbox approval expired during revocation");
                }
                (result == ApprovalGate.Result.ALLOW_ONCE ? onceNetwork : network).add(domain);
            } finally {
                lock.unlock();
            }
        } else {
            throw new IllegalArgumentException("Sandbox access kind must be filesystem, network or revoke");
        }
    }

    private ApprovalGate.Result approve(
            final String kind, final String target, final boolean write, final PermissionService approvalPermissions) {
        if (task != null) {
            throw denied("approval-required", kind + ": " + target);
        }
        final var result = approvalPermissions.approveSandbox(
                "Open sandbox " + (write ? "read/write" : "read") + " access?",
                kind + ": " + target + ". Tool consent and permission bypass do not grant sandbox access.",
                Map.of("kind", kind, "target", target, "write", write));
        if (result == null || result == ApprovalGate.Result.DENY) {
            throw new SecurityException("Sandbox access denied: " + kind + ": " + target);
        }
        return result;
    }

    private void addPath(final Path path, final boolean write, final boolean once, final long requestedGeneration) {
        lock.lock();
        try {
            ensureOpen();
            if (generation != requestedGeneration) {
                throw new SecurityException("Sandbox approval expired during revocation");
            }
            rejectHardDeny(path, write);
            final var canonical = SandboxPaths.canonical(path);
            (once ? (write ? onceWrites : onceReads) : (write ? writes : reads)).add(canonical);
        } finally {
            lock.unlock();
        }
    }

    private long currentGeneration() {
        lock.lock();
        try {
            ensureOpen();
            return generation;
        } finally {
            lock.unlock();
        }
    }

    private void checkGeneration(final long expected) {
        lock.lock();
        try {
            ensureOpen();
            if (generation != expected) {
                throw new SecurityException("Sandbox approval expired during revocation");
            }
        } finally {
            lock.unlock();
        }
    }

    private void rejectUnsafeWriteRoot(final Path path) {
        final var actual = SandboxPaths.canonical(path);
        final var home = SandboxPaths.canonical(Path.of(System.getProperty("user.home")));
        if (home.startsWith(actual)
                || actual.equals(Path.of("/tmp"))
                || List.of("/usr", "/bin", "/sbin", "/lib", "/lib64", "/etc", "/proc", "/sys", "/dev", "/run", "/boot")
                        .stream()
                        .map(Path::of)
                        .anyMatch(actual::startsWith)) {
            throw new SecurityException("Sandbox refuses a broad home, temporary or system write root: " + path);
        }
    }

    private void rejectHardDeny(final Path path, final boolean write) {
        if (!path.isAbsolute() || !path.equals(path.normalize())) {
            throw new SecurityException("Sandbox paths must be absolute and normalized: " + path);
        }
        final var actual = SandboxPaths.canonical(path);
        if (paths.denied(path, write)
                || (control != null && (actual.startsWith(control) || control.startsWith(actual)))) {
            throw new SecurityException("Sandbox hard deny (approval cannot override): " + path);
        }
        if (write) {
            rejectUnsafeWriteRoot(path);
        }
    }

    @Override
    public Command launch(final ProcessBuilder builder) throws IOException {
        return launch(builder, permissions);
    }

    public Command launchControllerCommand(final ProcessBuilder builder) throws IOException {
        if (controllerCredentials.isEmpty()) {
            throw new SecurityException("Missing controller command scope");
        }
        return launch(builder, permissions);
    }

    private Command launch(final ProcessBuilder builder, final PermissionService approvalPermissions)
            throws IOException {
        final long requestedGeneration;
        lock.lock();
        try {
            ensureOpen();
            requestedGeneration = generation;
            if (task != null) {
                if (task.mode() == io.yupiik.ia.agent.core.configuration.AgentMode.PLAN) {
                    throw denied("plan-command", builder.command().getFirst());
                }
                validateRepository();
            }
            if (!enabled(approvalPermissions)) {
                return launchUnconfined(builder);
            }
        } finally {
            lock.unlock();
        }
        requirePath(builder.directory().toPath(), false, approvalPermissions);
        lock.lock();
        try {
            ensureOpen();
            checkGeneration(requestedGeneration);
            if (!enabled(approvalPermissions)) {
                return launchUnconfined(builder);
            }
            final var snapshot = snapshot();
            final var controller = !controllerCredentials.isEmpty();
            final var exact = controller
                    ? controllerCredentials.getFirst().exactArgv()
                    : task == null ? null : task.credentialCommand();
            if (exact != null) {
                final var executable = Path.of(exact.getFirst());
                if (!exact.equals(builder.command())
                        || !task.workspace().equals(builder.directory().toPath())
                        || !executable.startsWith(task.workspace())
                        || !SandboxPaths.canonical(executable).equals(executable)
                        || (controller
                                && (!Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS)
                                        || !Files.isExecutable(executable)
                                        || !paths.allowed(executable, false)))
                        || snapshot.write().stream().anyMatch(path -> !path.startsWith(task.scratch()))) {
                    throw new SecurityException(
                            "Credential command requires the exact configured argv and read-only workspace");
                }
            }
            final var reference = new AtomicReference<Command>();
            final Runnable released = () -> {
                final var current = reference.get();
                if (current != null) {
                    commands.remove(current);
                }
            };
            final Command handle;
            final var os = System.getProperty("os.name");
            if (controller) {
                if (!"Linux".equals(os)
                        || controllerCommandAttempted
                        || !builder.environment().isEmpty()) {
                    throw new SecurityException("Controller command is Linux-only, input-free and single-use");
                }
                controllerCommandAttempted = true;
            }
            if ("Linux".equals(os)) {
                if (linux == null) {
                    linux = new LinuxSandbox(control, helperExecutable);
                }
                try {
                    handle = linux.launch(
                            builder,
                            snapshot,
                            scratch,
                            released,
                            commandEnvironment(),
                            socketBridges,
                            task != null,
                            task,
                            task == null ? null : task.git());
                } catch (final IOException | RuntimeException failure) {
                    commandEgressAttempted |= !snapshot.domains().isEmpty();
                    throw failure;
                }
            } else if (List.of("Mac OS X", "Darwin").contains(os)) {
                if (!experimentalMacOs) {
                    throw new IOException("Native macOS sandbox requires explicit sandbox.macOs.experimental=true; "
                            + "experimental offline execution only, no host fallback");
                }
                if (!socketBridges.isEmpty()) {
                    throw new IOException("Sandbox Unix socket bridges are Linux-only; no host fallback");
                }
                if (!environment.inherit().isEmpty() || !environment.set().isEmpty()) {
                    throw new IOException(
                            "Custom sandbox command environment is not supported on macOS; no host fallback");
                }
                handle = macOs(snapshot).launch(builder, released, true);
            } else {
                throw new IOException("Native sandbox backend not qualified for " + os
                        + "; refusing execution, never falling back to the host shell");
            }
            reference.set(handle);
            commands.add(handle);
            handle.process().onExit().thenRun(() -> {
                handle.close();
                commands.remove(handle);
            });
            onceReads.clear();
            onceWrites.clear();
            onceNetwork.clear();
            return handle;
        } finally {
            lock.unlock();
        }
    }

    private MacOsSandbox macOs(final Snapshot snapshot) {
        final var rules = snapshot.rules();
        final var runtimeReads = new ArrayList<>(rules.get("read"));
        // Explicit OS runtime reads; these do not grant home directories or runtime configuration.
        for (final var runtime : List.of(
                "/bin",
                "/sbin",
                "/usr/bin",
                "/usr/sbin",
                "/usr/lib",
                "/System/Library",
                "/System/Volumes/Preboot/Cryptexes/OS/usr/lib",
                "/private/preboot/Cryptexes/OS/usr/lib",
                "/dev/null",
                "/dev/random",
                "/dev/urandom")) {
            if (Files.exists(Path.of(runtime))) {
                runtimeReads.add(runtime);
            }
        }
        final var denyReads = new ArrayList<>(rules.get("denyRead"));
        denyReads.add(control.toString());
        return new MacOsSandbox(
                workdir,
                project,
                scratch,
                runtimeReads,
                rules.get("write"),
                denyReads,
                rules.get("denyWrite"),
                snapshot.domains());
    }

    /** Called under the policy lock so a concurrent mode switch also owns this command's lifetime. */
    private Command launchUnconfined(final ProcessBuilder builder) throws IOException {
        final var handle = new SandboxCommand(builder.start(), () -> {});
        commands.add(handle);
        handle.process().onExit().thenRun(() -> {
            handle.close();
            commands.remove(handle);
        });
        return handle;
    }

    private Snapshot snapshot() {
        final var expanded = paths.mountSnapshot();
        final var read = new ArrayList<>(expanded.get("read"));
        read.addAll(reads);
        read.addAll(onceReads);
        final var write = new ArrayList<>(expanded.get("write"));
        write.addAll(writes);
        write.addAll(onceWrites);
        final var denyWrite = new ArrayList<>(expanded.get("denyWrite"));
        if ((task == null || !task.repositoryControl())
                && Files.exists(project.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            denyWrite.add(project.resolve(".git"));
        }
        final var rules = new java.util.HashMap<>(paths.rules());
        for (final var entry : Map.of("read", List.of(reads, onceReads), "write", List.of(writes, onceWrites))
                .entrySet()) {
            final var grantedRules = new ArrayList<>(rules.get(entry.getKey()));
            entry.getValue().forEach(grants -> grants.forEach(path -> grantedRules.add(path.toString())));
            rules.put(entry.getKey(), List.copyOf(grantedRules));
        }
        final var deniedWrites = new ArrayList<>(rules.get("denyWrite"));
        if (task == null || !task.repositoryControl()) {
            deniedWrites.add(project.resolve(".git").toString());
        }
        rules.put("denyWrite", List.copyOf(deniedWrites));
        return new Snapshot(read, write, expanded.get("denyRead"), denyWrite, combinedDomains(true), Map.copyOf(rules));
    }

    private List<String> combinedDomains(final boolean includeOnce) {
        final var all = new ArrayList<>(domains);
        all.addAll(network);
        if (includeOnce) {
            all.addAll(onceNetwork);
        }
        return all;
    }

    private static boolean granted(final Path path, final List<Path> grants) {
        return grants.stream().anyMatch(path::startsWith);
    }

    @Override
    public void revoke() {
        lock.lock();
        try {
            generation++;
            if (task != null) {
                revoked = true;
            }
            children.forEach(SessionSandbox::revoke);
            cleanupReservations();
            resources.forEach(this::closeResource);
            // A close request is not completion. Registrations remain until their owner releases
            // them (HTTP does this in its worker's finally block, after closing the exchange).
            commands.forEach(Command::close);
            reads.clear();
            writes.clear();
            network.clear();
            onceReads.clear();
            onceWrites.clear();
            onceNetwork.clear();
            networkApprovalCompleted.signalAll();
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
            closed = true;
            revoke();
            children.forEach(SessionSandbox::close);
            retireChildren();
            if (control != null) {
                try (final var files = Files.walk(control)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (final IOException ignored) {
                            // Private controller state remains inaccessible if the OS cannot remove it.
                        }
                    });
                } catch (final IOException ignored) {
                    // Already removed.
                }
            }
            if (ownedScratch && (task == null || resourcesDrained())) {
                deletePrivateTree(scratch);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Sandbox approvalView(final PermissionService approvalPermissions) {
        if (task != null) {
            final var childScratch = createChildScratch();
            try {
                final var childMode = task.mode() == io.yupiik.ia.agent.core.configuration.AgentMode.PLAN
                                || approvalPermissions.mode() == io.yupiik.ia.agent.core.configuration.AgentMode.PLAN
                        ? io.yupiik.ia.agent.core.configuration.AgentMode.PLAN
                        : task.mode();
                return child(
                        new TaskSandboxPolicy(
                                java.util.UUID.randomUUID().toString(),
                                childMode,
                                task.taskDirectory(),
                                task.workspace(),
                                childScratch,
                                task.tools(),
                                List.of(),
                                task.allowedDomains(),
                                task.repositoryControl()
                                        && childMode != io.yupiik.ia.agent.core.configuration.AgentMode.PLAN,
                                task.credentials(),
                                task.credentialResolver(),
                                null),
                        approvalPermissions);
            } catch (final java.io.UncheckedIOException error) {
                throw new IllegalStateException("Cannot provision private child scratch", error);
            } finally {
                lock.lock();
                try {
                    cleanupReservation(childScratch);
                } finally {
                    lock.unlock();
                }
            }
        }
        return new ApprovalView(Objects.requireNonNull(approvalPermissions, "permissions"));
    }

    @Override
    public TaskSandboxPolicy taskPolicy() {
        return task;
    }

    private SandboxEnvironmentConfiguration commandEnvironment() {
        if (!controllerCredentials.isEmpty()) {
            final var values = new java.util.HashMap<String, String>();
            for (final var grant : controllerCredentials) {
                values.put(grant.environment(), controllerCredentialResolver.resolve(grant));
            }
            return new SandboxEnvironmentConfiguration(List.of(), values);
        }
        if (task == null || (task.credentials().isEmpty() && task.git() == null)) {
            return environment;
        }
        // Launch holds the scope lock; resolved values never enter the retained configuration.
        final var values = new java.util.HashMap<String, String>();
        if (task.git() != null) {
            values.putAll(task.git().environment());
        }
        for (final var grant : task.credentials()) {
            if (values.containsKey(grant.environment())) {
                throw new SecurityException("Credential binding conflicts with private Git environment");
            }
            values.put(grant.environment(), task.credentialResolver().resolve(grant));
        }
        return new SandboxEnvironmentConfiguration(List.of(), values);
    }

    /** Controller-owned, single-use child scratch reservation; arbitrary sibling paths are never accepted. */
    public Path createChildScratch() {
        lock.lock();
        try {
            ensureOpen();
            if (task == null) {
                throw new IllegalStateException("Child scratch reservations require a mandatory task scope");
            }
            retireChildren();
            final var directory = Files.createTempDirectory(
                    scratch.getParent(),
                    "child-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            childScratchReservations.add(directory);
            return directory;
        } catch (final IOException error) {
            throw new java.io.UncheckedIOException("Cannot provision private child scratch", error);
        } finally {
            lock.unlock();
        }
    }

    /** A child gets independent grants/lifetime and a concrete immediate-parent ceiling. */
    public SessionSandbox child(final TaskSandboxPolicy restriction, final PermissionService childPermissions) {
        lock.lock();
        var transferred = false;
        try {
            ensureOpen();
            if (task == null
                    || restriction.git() != null
                    || !restriction.tools().stream().allMatch(task.tools()::contains)
                    || (restriction.mode() == io.yupiik.ia.agent.core.configuration.AgentMode.BUILD
                            && task.mode() == io.yupiik.ia.agent.core.configuration.AgentMode.PLAN)
                    || !restriction.workspace().equals(task.workspace())
                    || !restriction.taskDirectory().equals(task.taskDirectory())
                    || restriction.scratch().equals(scratch)
                    || !restriction.scratch().getParent().equals(scratch.getParent())
                    || (restriction.repositoryControl() && !task.repositoryControl())
                    || !task.credentials().containsAll(restriction.credentials())
                    || (!restriction.credentials().isEmpty()
                            && restriction.credentialResolver() != task.credentialResolver())) {
                throw new SecurityException("Child task exceeds immediate parent authority");
            }
            new SandboxPolicyResolver().requireNetworkSubset(restriction.allowedDomains(), task.allowedDomains());
            if (!childScratchReservations.contains(restriction.scratch())) {
                throw new SecurityException("Child scratch was not freshly reserved by this immediate parent");
            }
            // Freeze the parent's already-expanded roots; never re-anchor its scratch to the child.
            final var fs = configuration.filesystem();
            final var parentRoot = new SandboxConfiguration(
                    true,
                    configuration.helper(),
                    new io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration(
                            fs.allowRead().stream()
                                    .filter(p -> !p.equals(scratch.toString()))
                                    .toList(),
                            fs.allowWrite().stream()
                                    .filter(p -> !p.equals(scratch.toString()))
                                    .toList(),
                            append(fs.denyRead(), scratch.toString()),
                            fs.denyWrite()),
                    configuration.network(),
                    List.of(),
                    configuration.macOs(),
                    configuration.environment(),
                    configuration.unix());
            final var child = new SessionSandbox(
                    new SandboxPolicyResolver().resolve(parentRoot, restriction),
                    restriction.taskDirectory(),
                    restriction.workspace(),
                    childPermissions,
                    restriction.scratch(),
                    restriction,
                    true);
            child.ownerChildren = children;
            children.add(child);
            childScratchReservations.remove(restriction.scratch());
            transferred = true;
            return child;
        } finally {
            if (!transferred && restriction != null) {
                cleanupReservation(restriction.scratch());
            }
            lock.unlock();
        }
    }

    private void cleanupReservations() {
        for (final var reservation : List.copyOf(childScratchReservations)) {
            cleanupReservation(reservation);
        }
    }

    private void cleanupReservation(final Path reservation) {
        if (childScratchReservations.contains(reservation)) {
            deletePrivateTree(reservation);
            if (!Files.exists(reservation, LinkOption.NOFOLLOW_LINKS)) {
                childScratchReservations.remove(reservation);
            }
        }
    }

    private void retireChildren() {
        // Keep failed or still-running descendants as debt, never as a cancellation receipt.
        children.removeIf(child -> {
            child.lock.lock();
            try {
                return child.closed && child.resourcesDrained();
            } finally {
                child.lock.unlock();
            }
        });
    }

    private static List<String> append(final List<String> rules, final String rule) {
        final var result = new ArrayList<>(rules);
        result.add(rule);
        return List.copyOf(result);
    }

    @Override
    public AutoCloseable own(final AutoCloseable resource) {
        lock.lock();
        try {
            try {
                ensureOpen();
            } catch (final RuntimeException failure) {
                // A rejected registration has no owner release receipt. Closing it only requests
                // shutdown, so this scope cannot subsequently certify positive drainage.
                resourceCloseFailed = true;
                closeResource(resource);
                throw failure;
            }

            resources.add(resource);
            return () -> {
                lock.lock();
                try {
                    resources.remove(resource);
                    if (closed) {
                        resourcesDrained();
                    }
                } finally {
                    lock.unlock();
                }
            };
        } finally {
            lock.unlock();
        }
    }

    private void closeResource(final AutoCloseable resource) {
        try {
            resource.close();
        } catch (final Exception ignored) {
            resourceCloseFailed = true;
            // Continue revoking the other resources; no claim of remote effect rollback.
        }
    }

    /** Persistent mandatory scope idle proof: every derived child must be terminally drained. */
    public boolean resourcesQuiescent() {
        lock.lock();
        try {
            retireChildren();
            return task != null
                    && "Linux".equals(System.getProperty("os.name"))
                    && !resourceCloseFailed
                    && !commandEgressAttempted
                    && commands.isEmpty()
                    && resources.isEmpty()
                    && childScratchReservations.isEmpty()
                    && children.stream().allMatch(SessionSandbox::resourcesDrained);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean resourcesDrained() {
        lock.lock();
        try {
            retireChildren();
            // Linux command handles own a PID namespace and wait for its launcher on close.
            // No such claim is made here for experimental or unknown process backends.
            final var drained = task != null
                    && (closed || revoked)
                    && !resourceCloseFailed
                    && !commandEgressAttempted
                    && "Linux".equals(System.getProperty("os.name"))
                    && commands.isEmpty()
                    && resources.isEmpty()
                    && childScratchReservations.isEmpty()
                    && children.stream().allMatch(SessionSandbox::resourcesDrained);
            if (drained && closed && ownedScratch) {
                deletePrivateTree(scratch);
                if (Files.exists(scratch, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
                // Concurrent set removal needs no parent lock (parent -> child is the lock order).
                final var owner = ownerChildren;
                if (owner != null) {
                    owner.remove(this);
                    ownerChildren = null;
                }
            }
            return drained;
        } finally {
            lock.unlock();
        }
    }

    private TaskSandboxDeniedException denied(final String reason, final String target) {
        return new TaskSandboxDeniedException(task.scopeId(), reason, target);
    }

    /** Inspect metadata as data only: no git/config/helper execution in the controller. */
    private void validateRepository() {
        if (task == null) {
            return;
        }
        final var git = task.workspace().resolve(".git");
        try {
            if (!Files.exists(git, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            var directory = git;
            if (Files.isRegularFile(git, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.size(git) > 8192) {
                    throw denied("git-indirection", git.toString());
                }
                final var text = Files.readString(git).strip();
                if (!text.startsWith("gitdir: ")) {
                    throw denied("git-indirection", git.toString());
                }
                directory = task.workspace().resolve(text.substring(8)).normalize();
            }
            requireRepositoryContained(directory);
            validateGitMetadata(directory, false, 0);
        } catch (final IOException error) {
            throw new SecurityException("Cannot validate task Git metadata", error);
        }
    }

    private void requireRepositoryContained(final Path path) {
        if (!path.startsWith(task.workspace()) || !SandboxPaths.canonical(path).startsWith(task.workspace())) {
            throw denied("git-indirection", path.toString());
        }
    }

    private void validateGitMetadata(final Path directory, final boolean objects, final int depth) throws IOException {
        requireRepositoryContained(directory);
        if (depth > 8) {
            throw denied("git-indirection", "Git metadata indirection is cyclic or too deep");
        }
        final var reference = directory.resolve(objects ? "info/alternates" : "commondir");
        if (Files.exists(reference, LinkOption.NOFOLLOW_LINKS)) {
            requireRepositoryContained(reference);
            if (Files.size(reference) > 8192) {
                throw denied("git-indirection", reference.toString());
            }
            for (final var line : Files.readAllLines(reference)) {
                if (!line.isBlank()) {
                    validateGitMetadata(directory.resolve(line).normalize(), objects, depth + 1);
                }
            }
        }
        if (!objects) {
            validateGitMetadata(directory.resolve("objects"), true, depth + 1);
        }
    }

    @Override
    public void checkActive() {
        lock.lock();
        try {
            ensureOpen();
        } finally {
            lock.unlock();
        }
    }

    /** Borrows policy, grants and command lifetime; never owns the session. */
    private final class ApprovalView implements Sandbox {
        private final PermissionService approvalPermissions;

        private ApprovalView(final PermissionService approvalPermissions) {
            this.approvalPermissions = approvalPermissions;
        }

        @Override
        public Sandbox approvalView(final PermissionService permissions) {
            return SessionSandbox.this.approvalView(permissions);
        }

        @Override
        public boolean enabled() {
            return SessionSandbox.this.enabled(approvalPermissions);
        }

        @Override
        public TaskSandboxPolicy taskPolicy() {
            return task;
        }

        @Override
        public AutoCloseable own(final AutoCloseable resource) {
            return SessionSandbox.this.own(resource);
        }

        @Override
        public Path tempDir() {
            return scratch;
        }

        @Override
        public void requireRead(final Path path) {
            requirePath(path, false, approvalPermissions);
        }

        @Override
        public void requireWrite(final Path path) {
            requirePath(path, true, approvalPermissions);
        }

        @Override
        public void requireNetwork(final URI uri) {
            SessionSandbox.this.requireNetwork(uri, approvalPermissions);
        }

        @Override
        public void request(final String kind, final String target, final boolean write) {
            SessionSandbox.this.request(kind, target, write, approvalPermissions);
        }

        @Override
        public Command launch(final ProcessBuilder builder) throws IOException {
            return SessionSandbox.this.launch(builder, approvalPermissions);
        }

        @Override
        public void revoke() {
            SessionSandbox.this.revoke();
        }

        @Override
        public void close() {
            // Borrowed view: only the root session closes the boundary.
        }
    }

    private void ensureOpen() {
        if (revoked) {
            throw denied("revoked", task.scopeId());
        }
        if (closed) {
            throw new IllegalStateException("Sandbox session is closed");
        }
    }

    public static Path tempDirFor(final Path workdir) {
        return Path.of("/tmp/yca-work").resolve(workspaceId(workdir));
    }

    private static String workspaceId(final Path workdir) {
        return identityId(workdir.toAbsolutePath().normalize().toString());
    }

    private static String identityId(final String identity) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 24);
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void secureDirectory(final Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(
                    directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        if (Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getOwner(directory).equals(Files.getOwner(Path.of(System.getProperty("user.home"))))
                || Files.getPosixFilePermissions(directory).stream()
                        .anyMatch(
                                p -> p.name().startsWith("OTHERS_") || p.name().startsWith("GROUP_"))) {
            throw new IOException(
                    "Sandbox scratch directory must be owned by the current user and mode 0700: " + directory);
        }
    }

    private static void deletePrivateTree(final Path directory) {
        // Descriptor-relative operations prevent a replaced child/symlink from redirecting
        // recursive cleanup outside this leaf. Fail closed on filesystems without this support.
        try (final var parent = Files.newDirectoryStream(directory.getParent())) {
            if (parent instanceof SecureDirectoryStream<Path> secure) {
                deletePrivateEntry(secure, directory.getFileName());
            }
        } catch (final IOException ignored) {
            // Never broaden deletion to the shared base if private cleanup is unavailable.
        }
    }

    private static void deletePrivateEntry(final SecureDirectoryStream<Path> parent, final Path name)
            throws IOException {
        final var attributes = parent.getFileAttributeView(
                        name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes();
        if (attributes.isDirectory()) {
            try (final var children = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                for (final var child : children) {
                    deletePrivateEntry(children, child.getFileName());
                }
            }
            parent.deleteDirectory(name);
        } else {
            parent.deleteFile(name);
        }
    }
    /** Immutable per-command capability snapshot; changes never widen a running command. */
    public record Snapshot(
            List<Path> read,
            List<Path> write,
            List<Path> denyRead,
            List<Path> denyWrite,
            List<String> domains,
            Map<String, List<String>> rules) {
        public Snapshot(
                final List<Path> read,
                final List<Path> write,
                final List<Path> denyRead,
                final List<Path> denyWrite,
                final List<String> domains) {
            this(
                    read,
                    write,
                    denyRead,
                    denyWrite,
                    domains,
                    Map.of(
                            "read", read.stream().map(Path::toString).toList(),
                            "write", write.stream().map(Path::toString).toList(),
                            "denyRead", denyRead.stream().map(Path::toString).toList(),
                            "denyWrite", denyWrite.stream().map(Path::toString).toList()));
        }

        public Snapshot {
            read = List.copyOf(read);
            write = List.copyOf(write);
            denyRead = List.copyOf(denyRead);
            denyWrite = List.copyOf(denyWrite);
            domains = List.copyOf(domains);
            rules = rules.entrySet().stream()
                    .collect(java.util.stream.Collectors.toUnmodifiableMap(
                            Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
        }
    }
}
