/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.ia.agent.bestie.secrets.BestieVaultConfiguration;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.SystemdCredentialUnlock;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.ui.BestieVaultPrompts;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/** Lazy home-owned lifecycle. Construction/management navigation never reads a credential or opens a vault. */
@ApplicationScoped
public class BestieVaultService implements AutoCloseable {
    private final Path directory;
    private final BestieVaultConfiguration configuration;
    private final VaultUnlock unlock;
    private final BestieInvocationPolicy policy;
    private final Runnable authority;
    private final BestieVaultPrompts prompts;
    private final ReentrantLock lock = new ReentrantLock();
    private Pkcs12Vault vault;
    private boolean closed;

    public BestieVaultService(
            final BestieProductProfile profile,
            final BestieVaultConfiguration configuration,
            final BestieInvocationPolicy policy,
            final BestieVaultPrompts prompts,
            final List<VaultUnlock> backends) {
        // Fusion's delegating subclass calls this constructor with null dependencies.
        // It must not resolve configuration or allocate owned resources for that proxy.
        this.directory = profile == null ? null : profile.home().resolve("secrets");
        this.configuration = configuration;
        this.unlock = profile == null ? null : unlock(configuration, policy, prompts, backends);
        this.policy = policy;
        this.prompts = prompts;
        this.authority = profile == null
                ? null
                : () -> {
                    try {
                        ServiceAdmissionGate.privatePath(profile.home(), true);
                    } catch (final IOException failure) {
                        throw new SecurityException("Private Bestie home is unavailable");
                    }
                };
    }

    public static BestieVaultService standalone(
            final Path directory,
            final VaultUnlock unlock,
            final BestieInvocationPolicy policy,
            final Runnable authority,
            final BestieVaultPrompts prompts) {
        return new BestieVaultService(directory, unlock, policy, authority, prompts);
    }

    private BestieVaultService(
            final Path directory,
            final VaultUnlock unlock,
            final BestieInvocationPolicy policy,
            final Runnable authority,
            final BestieVaultPrompts prompts) {
        this.directory = Objects.requireNonNull(directory);
        this.configuration = BestieVaultConfiguration.standalone();
        this.unlock = Objects.requireNonNull(unlock);
        this.policy = Objects.requireNonNull(policy);
        this.authority = Objects.requireNonNull(authority);
        this.prompts = Objects.requireNonNull(prompts);
    }

    private static VaultUnlock unlock(
            final BestieVaultConfiguration configuration,
            final BestieInvocationPolicy policy,
            final BestieVaultPrompts prompts,
            final List<VaultUnlock> backends) {
        if (backends.size() > 1) {
            throw new IllegalStateException("Ambiguous vault unlock backend");
        }
        if (!backends.isEmpty()) {
            return backends.getFirst();
        }
        return Optional.ofNullable(configuration.credentialFile())
                .<VaultUnlock>map(value -> new SystemdCredentialUnlock(Path.of(value)))
                .orElseGet(() -> policy.interactive()
                        ? VaultUnlock.interactive(prompts)
                        : (ignored, purpose) -> CompletableFuture.failedFuture(
                                new SecurityException("Unattended vault credential is not configured")));
    }

    public Pkcs12Vault vault() {
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Vault is closed");
            }
            authority.run();
            if (vault == null) {
                ServiceAdmissionGate.privatePath(directory.getParent(), true);
                try {
                    Files.createDirectory(
                            directory,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                } catch (final FileAlreadyExistsException alreadyExists) {
                    // An existing directory must pass the same ownership and no-alias checks.
                }
                ServiceAdmissionGate.privatePath(directory, true);
                vault = new Pkcs12Vault(
                        directory, unlock, new VaultUnlock.Policy(policy.interactive()), authority, configuration);
            }
            return vault;
        } catch (final IOException failure) {
            throw new IllegalStateException("Private vault storage is unavailable");
        } finally {
            lock.unlock();
        }
    }

    @Override
    @Destroy
    public void close() {
        final Pkcs12Vault retired;
        lock.lock();
        try {
            closed = true;
            retired = vault;
            vault = null;
        } finally {
            lock.unlock();
        }
        // Callbacks and authorized-use revalidation can enter this service from the vault.
        // Fence lookup first, then drain without holding the lifecycle lock.
        try {
            prompts.close();
        } finally {
            if (retired != null) {
                retired.close();
            }
        }
    }
}
