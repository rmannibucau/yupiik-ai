/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
/* Test fixture, not an executable launcher or cleanup observer.
 * Compile with current target/classes first. UI comes only from the explicitly pinned packaged jar.
 * Separate external containment qualification is required before activation, including cleanup observation.
 * The reviewed activation packet MUST pin the complete target-class trees and runtime classpath, not infer
 * code identity from the UI archive SHA; generated-subclass checks are not identity pins.
 * Private pipe methods must never be routed to stdout/stderr, argv, environment or transcripts.
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieRuntimeConfiguration;
import io.yupiik.ia.agent.bestie.secrets.BestieVaultConfiguration;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieSecretsPage;
import io.yupiik.ia.agent.bestie.ui.BestieServicePages;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.core.configuration.MemoryConfiguration;
import io.yupiik.ia.agent.core.configuration.MemoryMode;
import io.yupiik.ia.agent.core.configuration.SkillsConfiguration;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import java.io.IOException;
import java.io.Writer;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** An embedding test fixture requiring separate external containment qualification and cleanup observation. */
public final class SecretsBrowserFixture implements AutoCloseable {
    private static final Pattern UI_SHA256 = Pattern.compile("[0-9a-f]{64}");
    private final String uiSha;
    private final Path root;
    private final Path home;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private Path ui;
    private Generation generation;
    private byte[] beforeCancel;
    private boolean sent;
    private boolean closed;
    private boolean cleanupFailed;
    private String initialPairing;

    private enum State {
        INITIAL,
        MARKED,
        CHECKED,
        REOPENING,
        REOPENED,
        TERMINAL
    }

    private State state = State.INITIAL;

    private static State next(final State current, final String command) {
        if (current == State.INITIAL && "MARK_CANCEL".equals(command)) {
            return State.MARKED;
        }
        if (current == State.MARKED && "CHECK_CANCEL".equals(command)) {
            return State.CHECKED;
        }
        if (current == State.CHECKED && "REOPEN_SAME_VAULT".equals(command)) {
            return State.REOPENING;
        }
        throw new IllegalStateException("Fixture control order");
    }

    private static final class Generation {
        private final List<Instance<?>> handles = new ArrayList<>();
        private ExecutorService executor;
        private BestieAccessCapabilities capabilities;
        private RuntimeContainer container;
        private URLClassLoader resources;
        private BestieManagementHttpServer server;
        private JsonMapper mapper;
        private BestieVaultPrompts prompts;
        private BestieVaultService service;
        private Path configurationHome;
        private boolean retired;

        private void configurationUnchanged() throws IOException {
            // All ordinary/base/overlay/lock/journal/metadata paths began absent.
            // Only the existing vault journey may create entries beneath this home.
            try (final var children = Files.list(configurationHome)) {
                require(children.allMatch(path -> path.getFileName().toString().equals("secrets")));
            }
        }

        private void close(final long deadline) {
            require(!retired);
            retired = true;
            final var failures = new ArrayList<Throwable>();
            final List<AutoCloseable> owned = new ArrayList<>();
            if (server != null) {
                owned.add(server);
            }
            if (capabilities != null) {
                owned.add(capabilities);
            }
            owned.addAll(handles.reversed());
            if (container != null) {
                owned.add(container);
            }
            if (resources != null) {
                owned.add(resources);
            }
            for (final var resource : owned) {
                try {
                    resource.close();
                } catch (final Exception | Error failure) {
                    failures.add(failure);
                }
            }
            if (executor != null) {
                executor.shutdownNow();
                // Clear interruption for the bounded cleanup await, then restore it.
                final var interrupted = Thread.interrupted();
                try {
                    require(executor.awaitTermination(
                            Math.max(1, Math.min(TimeUnit.SECONDS.toNanos(5), deadline - System.nanoTime())),
                            TimeUnit.NANOSECONDS));
                } catch (final InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    failures.add(failure);
                } catch (final RuntimeException failure) {
                    failures.add(failure);
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            if (configurationHome != null) {
                try {
                    configurationUnchanged();
                } catch (final IOException | RuntimeException failure) {
                    failures.add(failure);
                }
            }
            require(failures.isEmpty() && System.nanoTime() < deadline);
        }

        private <T> T bean(final Class<T> type) {
            final var handle = container.lookup(type);
            handles.add(handle);
            return handle.instance();
        }
    }

    private SecretsBrowserFixture(final Path parent, final String uiSha) throws IOException {
        this.uiSha = uiSha;
        require(Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                && Files.getPosixFilePermissions(parent).equals(PosixFilePermissions.fromString("rwx------")));
        root = Files.createTempDirectory(
                parent,
                "secrets-journey-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            home = Files.createDirectory(
                    root.resolve("home"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (final IOException | RuntimeException failure) {
            try {
                Files.delete(root);
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Operational: invocation requires a separately reviewed activation packet and external containment qualification. */
    public static SecretsBrowserFixture open(
            final Path privateParent, final Path packagedJar, final String expectedSha256) throws IOException {
        require(expectedSha256 != null && UI_SHA256.matcher(expectedSha256).matches());
        final var fixture = new SecretsBrowserFixture(privateParent, expectedSha256);
        try {
            fixture.start(packagedJar);
            return fixture;
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                fixture.close();
            } catch (final RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void start(final Path packagedJar) throws IOException {
        try (final var input = Files.newInputStream(packagedJar)) {
            try {
                require(uiSha.equals(HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()))));
            } catch (final java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("Fixture identity unavailable");
            }
        }
        ui = Files.createDirectory(
                root.resolve("ui"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (final var archive = new ZipFile(packagedJar.toFile())) {
            final var entries = archive.entries();
            while (entries.hasMoreElements()) {
                final var entry = entries.nextElement();
                if (!entry.getName().startsWith("META-INF/bestie/ui/") || entry.isDirectory()) {
                    continue;
                }
                final var destination = ui.resolve(entry.getName()).normalize();
                require(destination.startsWith(ui));
                createParents(ui, destination.getParent());
                Files.createFile(
                        destination,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try (final var input = archive.getInputStream(entry);
                        final var output = Files.newOutputStream(destination)) {
                    input.transferTo(output);
                }
            }
        }
        require(Files.isRegularFile(ui.resolve("META-INF/bestie/ui/index.html")));
        require(!Files.exists(home.resolve("secrets"), LinkOption.NOFOLLOW_LINKS));
        startGeneration(Long.MAX_VALUE);
        require(!Files.exists(home.resolve("secrets"), LinkOption.NOFOLLOW_LINKS));
    }

    private void startGeneration(final long deadline) throws IOException {
        final var g = new Generation();
        generation = g; // Register ownership before any fallible acquisition.
        g.configurationHome = home;
        g.configurationUnchanged();
        final var profile = new BestieProductProfile(
                home.resolve("ordinary"),
                home.resolve("ordinary/configuration.json"),
                home,
                home.resolve("bestie.json"));
        g.executor = Executors.newFixedThreadPool(4);
        g.capabilities = new BestieAccessCapabilities(Clock.systemUTC(), Set.of("manage"));
        g.resources = new URLClassLoader(new URL[] {ui.toUri().toURL()}, null);
        final var owner = new BestieManagement.Owner("private-home-owner");
        final var registry = new SecretRegistry(null, List.of(), null, List.of());
        g.container = ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieProductProfile.class, () -> profile))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, Configuration.class, () -> key -> Optional.empty()))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class,
                        BestieInvocationPolicy.class,
                        () -> BestieInvocationPolicy.resolve(List.of("bestie", "serve", "--interactive", "true"))))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, BestieManagement.Owner.class, () -> owner))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, ExecutorService.class, () -> g.executor))
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, SecretRegistry.class, () -> registry))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                || bean.type() == BestieVaultService.class
                                || bean.type() == BestieVaultConfiguration.class
                                || bean.type() == BestieSecretsPage.class
                                || bean.type() == BestieVaultPrompts.class
                                || bean.type() == JsonMapper.class
                                || bean.type()
                                        .getTypeName()
                                        .startsWith("io.yupiik.fusion.json.serialization.JsonCodec<");
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
        g.service = g.bean(BestieVaultService.class);
        final var page = g.bean(BestieSecretsPage.class);
        g.prompts = g.bean(BestieVaultPrompts.class);
        g.mapper = g.bean(JsonMapper.class);
        require(g.service.getClass() != BestieVaultService.class
                && page.getClass() != BestieSecretsPage.class
                && g.prompts.getClass() != BestieVaultPrompts.class);
        require(g.prompts.challenge() == null);
        require(System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
        // Explicit typed defaults: no model/runtime service, automatic memory or dispatcher.
        final var runtime = new BestieRuntimeConfiguration(
                home.toString(),
                new MemoryConfiguration(
                        false,
                        MemoryMode.AUTO,
                        2000,
                        0.2,
                        false,
                        1000,
                        200,
                        50,
                        2,
                        3,
                        true,
                        false,
                        home.resolve("memory/projects").toString()),
                new SkillsConfiguration(
                        false, true, List.of(home.resolve("skills").toString())));
        final var configuration = new BestieConfigurationService(profile, g.mapper, runtime);
        // These model-free services have no close lifecycle; the journal constructor only retains its path.
        // The container still admits only the original vault/page/prompts/mapper/codecs allowlist.
        final var tasks = new BestieServicePages(g.mapper, new BestieJournal(home.resolve("state/journal")))
                .configuration(configuration, "tasks");
        g.configurationUnchanged();
        g.server = new BestieManagementHttpServer(
                "127.0.0.1",
                0,
                new BestieManagement(Map.of("secrets", page, "tasks", tasks)),
                owner,
                g.capabilities,
                new BestieUiResources(g.resources),
                g.mapper);
        g.server.start();
    }

    /** One JSON line to the child's PRIVATE stdin pipe; caller owns writer and a finite write deadline. */
    public void writePrivateConfig(final Writer privatePipe) throws IOException {
        lifecycle.lock();
        try {
            require(!closed && !sent);
            sent = true;
            final var random = new SecureRandom();
            final var bytes = new byte[24];
            random.nextBytes(bytes);
            final var password = HexFormat.of().formatHex(bytes);
            random.nextBytes(bytes);
            final var longValue = "ab" + HexFormat.of().formatHex(bytes) + "yz";
            random.nextBytes(bytes);
            final var shortValue = "!" + HexFormat.of().formatHex(bytes, 0, 1) + "~";
            Arrays.fill(bytes, (byte) 0);
            initialPairing = generation.capabilities.createPairing();
            privatePipe.write(generation.mapper.toString(Map.of(
                    "schema",
                    1,
                    "management",
                    "http://127.0.0.1:" + generation.server.port(),
                    "pairing",
                    initialPairing,
                    "password",
                    password,
                    "longValue",
                    longValue,
                    "shortValue",
                    shortValue)));
            privatePipe.write('\n');
            privatePipe.flush();
        } finally {
            lifecycle.unlock();
        }
    }

    /** Fixed private-pipe controls only. Never answers a password challenge or mutates a vault. */
    public String control(final String command) throws IOException {
        lifecycle.lock();
        try {
            require(!closed && sent);
            final var file = home.resolve("secrets/vault.p12");
            if ("MARK_CANCEL".equals(command)) {
                final var selected = next(state, command);
                beforeCancel = Files.exists(file) ? Files.readAllBytes(file) : null;
                state = selected;
            } else if ("CHECK_CANCEL".equals(command)) {
                final var selected = next(state, command);
                final var after = Files.exists(file) ? Files.readAllBytes(file) : null;
                require(Arrays.equals(beforeCancel, after) && generation.prompts.challenge() == null);
                state = selected;
                beforeCancel = null;
            } else {
                throw new IllegalStateException("Unsupported fixture control");
            }
            return "OK";
        } catch (final IOException | RuntimeException failure) {
            state = State.TERMINAL;
            throw failure;
        } finally {
            lifecycle.unlock();
        }
    }

    private record VaultIdentity(Object key, long size, byte[] digest) {
        private boolean same(final VaultIdentity other) {
            return key.equals(other.key) && size == other.size && Arrays.equals(digest, other.digest);
        }
    }

    private VaultIdentity vaultIdentity() throws IOException {
        require(Files.isDirectory(home.resolve("secrets"), LinkOption.NOFOLLOW_LINKS));
        final var file = home.resolve("secrets/vault.p12");
        final var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        require(attributes.isRegularFile() && attributes.fileKey() != null);
        try (final var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            final var digest = MessageDigest.getInstance("SHA-256").digest(input.readAllBytes());
            final var after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            require(after.isRegularFile()
                    && attributes.fileKey().equals(after.fileKey())
                    && attributes.size() == after.size());
            return new VaultIdentity(attributes.fileKey(), attributes.size(), digest);
        } catch (final java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Digest unavailable");
        }
    }

    /** Exactly one reopen. The caller supplies one cap including retirement, startup and reply. */
    public void reopenSameVault(final Writer pipe, final long deadline) throws Exception {
        lifecycle.lockInterruptibly();
        try {
            require(!closed && sent && beforeCancel == null);
            state = next(state, "REOPEN_SAME_VAULT");
            require(generation.prompts.challenge() == null && System.nanoTime() < deadline);
            final var identity = vaultIdentity();
            final var old = generation;
            final var oldPort = old.server.port();
            old.close(deadline); // No new generation before every old close and positive executor await.
            require(identity.same(vaultIdentity()) && System.nanoTime() < deadline);
            startGeneration(deadline);
            require(generation.container != old.container && generation.service != old.service);
            require(generation.server.port() != oldPort && identity.same(vaultIdentity()));
            require(generation.prompts.challenge() == null
                    && !Thread.currentThread().isInterrupted()
                    && System.nanoTime() < deadline);
            final var pairing = generation.capabilities.createPairing();
            require(!pairing.equals(initialPairing));
            pipe.write(generation.mapper.toString(Map.of(
                    "schema",
                    1,
                    "kind",
                    "REOPENED",
                    "management",
                    "http://127.0.0.1:" + generation.server.port(),
                    "pairing",
                    pairing)));
            pipe.write('\n');
            pipe.flush();
            require(System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
            state = State.REOPENED;
        } catch (final Exception | Error failure) {
            state = State.TERMINAL;
            // Late acquisition remains owned, and is retired here even after caller cancellation.
            if (generation != null && !generation.retired) {
                try {
                    generation.close(deadline);
                } catch (final RuntimeException cleanup) {
                    cleanupFailed = true;
                    failure.addSuppressed(cleanup);
                }
            } else {
                cleanupFailed = true;
            }
            throw failure;
        } finally {
            lifecycle.unlock();
        }
    }

    private static void createParents(final Path base, final Path parent) throws IOException {
        var cursor = base;
        for (final var part : base.relativize(parent)) {
            cursor = cursor.resolve(part);
            if (!Files.exists(cursor)) {
                Files.createDirectory(
                        cursor, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
        }
    }

    private static void require(final boolean condition) {
        if (!condition) {
            throw new IllegalStateException("Fixture invariant failed");
        }
    }

    /** Observer still MUST positively verify process/listener/profile removal within its own deadline. */
    @Override
    public void close() {
        lifecycle.lock();
        try {
            if (closed) {
                require(!cleanupFailed);
                return;
            }
            final var priorFailure = cleanupFailed;
            cleanupFailed = true;
            closed = true;
            state = State.TERMINAL;
            final var failures = new ArrayList<Throwable>();
            if (generation != null && !generation.retired) {
                try {
                    generation.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
                } catch (final RuntimeException failure) {
                    failures.add(failure);
                }
            }
            try (final var paths = Files.walk(root)) {
                for (final var path :
                        paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    try {
                        Files.delete(path);
                    } catch (final IOException | RuntimeException failure) {
                        failures.add(failure);
                    }
                }
            } catch (final IOException | RuntimeException failure) {
                failures.add(failure);
            }
            cleanupFailed = priorFailure || !failures.isEmpty();
            require(!cleanupFailed);
        } finally {
            lifecycle.unlock();
        }
    }
}
