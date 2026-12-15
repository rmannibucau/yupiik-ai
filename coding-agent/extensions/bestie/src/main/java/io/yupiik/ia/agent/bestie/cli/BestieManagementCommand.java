/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.bestie.web.BestieManagementHttpServer;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

/** Explicit local control operation. Identity is injected by the owner authority, never a CLI credential. */
@DefaultScoped
@Command(
        name = {"bestie", "management"},
        description =
                "Serve Bestie owner management on loopback with single-use pairing; inspection never starts work.")
public class BestieManagementCommand implements Runnable, AutoCloseable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieManagement management;
    private final BestieManagement.Owner owner;
    private final BestieAccessCapabilities capabilities;
    private final BestieUiResources resources;
    private final RuntimeContainer container;
    private final JsonMapper mapper;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private BestieManagementHttpServer server;
    private boolean closed;

    public BestieManagementCommand(
            final Conf options,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final BestieAccessCapabilities capabilities,
            final BestieUiResources resources,
            final RuntimeContainer container,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.mapper = mapper;
        this.stdout = stdout;
        this.options = options;
        this.management = management;
        this.owner = owner;
        this.capabilities = capabilities;
        this.resources = resources;
        this.container = container;
    }

    @Override
    public void run() {
        final var hook = new Thread(this::close, "bestie-management-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            lifecycle.lock();
            try {
                if (closed || server != null) {
                    throw new IllegalStateException("Bestie management command already started or closed");
                }
                server = BestieManagementHttpServer.managed(
                        options.host(), options.port(), management, owner, capabilities, resources, container, mapper);
                server.start();
                final var host = options.host().contains(":") ? "[::1]" : options.host();
                stdout.stream().println("Bestie management listening on http://" + host + ":" + server.port() + "/");
                // Deliberate local control output, never a URL, access log, persisted state or HTTP response.
                stdout.stream()
                        .println("Single-use pairing credential (valid for five minutes): "
                                + capabilities.createPairing());
                if (options.allowConfiguration()) {
                    stdout.stream()
                            .println("Single-use Configuration pairing credential (valid for five minutes): "
                                    + capabilities.createConfigurationPairing());
                }
            } finally {
                lifecycle.unlock();
            }
            stopped.await();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            close();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (final IllegalStateException ignored) {
                // JVM already shutting down.
            }
        }
    }

    /** Stop only this listener. The container/controller retains ownership of all shared services. */
    @Override
    public void close() {
        lifecycle.lock();
        try {
            closed = true;
            try {
                if (server != null) {
                    server.close();
                }
            } finally {
                stopped.countDown();
            }
        } finally {
            lifecycle.unlock();
        }
    }

    @RootConfiguration("bestie.management")
    public record Conf(
            @Property(
                    defaultValue = "\"127.0.0.1\"",
                    documentation = "Explicit loopback literal; never a wildcard or hostname.")
            String host,

            @Property(
                    defaultValue = "6061",
                    documentation = "Management port; zero selects an ephemeral loopback port.")
            int port,

            @Property(
                    value = "allow-configuration",
                    defaultValue = "false",
                    documentation = "Issue a separate owner-only Configuration pairing credential.")
            boolean allowConfiguration) {
        public Conf(final String host, final int port) {
            this(host, port, false);
        }
    }
}
