/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.ia.agent.core.wiring.StdIoControl;
import io.yupiik.ia.agent.core.wiring.YcaPrefixShortcutConfigurationSource;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Registers the merged source without invoking its class-proxied, mapper-injected loader. */
@ApplicationScoped
public class BestieConfigurationLifecycle {
    private final ReentrantLock lock = new ReentrantLock();
    private final ArgsConfigSource args;
    private final BestieMergedConfiguration merged;
    private final BestieRuntimeConstraintConfigurationSource constraints;
    private boolean registered;
    private BestieInvocationPolicy invocationPolicy;

    public BestieConfigurationLifecycle(
            final ArgsConfigSource args,
            final BestieMergedConfiguration merged,
            final BestieRuntimeConstraintConfigurationSource constraints) {
        this.args = Objects.requireNonNull(args, "args");
        this.merged = Objects.requireNonNull(merged, "merged");
        this.constraints = Objects.requireNonNull(constraints, "constraints");
    }

    /** Inert subclass-proxy construction only. */
    protected BestieConfigurationLifecycle() {
        args = null;
        merged = null;
        constraints = null;
    }

    @Bean
    @DefaultScoped
    public StdIoControl.Installation stdioInstallation() {
        return StdIoControl.Installation.EXPLICIT;
    }

    /** Invocation input only: never consult merged configuration or instantiate an unlock backend. */
    @Bean
    @DefaultScoped
    public BestieInvocationPolicy invocationPolicy(final Args invocation) {
        lock.lock();
        try {
            if (invocationPolicy == null) {
                invocationPolicy = BestieInvocationPolicy.resolve(invocation.args());
            }
            return invocationPolicy;
        } finally {
            lock.unlock();
        }
    }

    public void register(@OnEvent @Order(Integer.MIN_VALUE + 1) final ConfigurationRegistration registration) {
        lock.lock();
        try {
            if (registered) {
                throw new IllegalStateException("Bestie JSON configuration already registered");
            }
            final var interactive = args.get("interactive");
            if (interactive != null) {
                BestieInvocationPolicy.parseInteractive(interactive);
            }
            constraints.profile();
            registration.addSource().accept(this::get);
            registered = true;
        } finally {
            lock.unlock();
        }
    }

    public String get(final String key) {
        final var mandatory = constraints.get(key);
        if (mandatory != null) {
            return mandatory;
        }
        // Mapper construction reads framework options. Do not even invoke the loader proxy for these.
        if (!key.startsWith("yca.") && !key.startsWith("otel.")) {
            return null;
        }
        final var explicit = new YcaPrefixShortcutConfigurationSource(args).get(key);
        if (explicit != null) {
            if (key.equals("yca.bestie.execution.tempRoot")
                    && !Path.of(explicit).isAbsolute()) {
                throw new IllegalArgumentException("Invocation scratch root must be absolute");
            }
            return explicit;
        }
        final var value = merged.get(key);
        if (value != null) {
            return value;
        }
        return switch (key) {
            case "yca.compaction.enabled" -> "true";
            case "yca.structuralCodeGraph.enabled", "yca.mavenRepositoryKnowledge.enabled" -> "false";
            default -> null;
        };
    }
}
