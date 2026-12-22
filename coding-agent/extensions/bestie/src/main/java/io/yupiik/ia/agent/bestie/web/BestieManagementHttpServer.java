/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.httpserver.jre.JreHttpServer;
import io.yupiik.fusion.httpserver.jre.JreHttpServerConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagementEndpoints;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.web.WebEndpointDispatcher;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Explicit, management-only listener composition. Construction does not bind or start work.
 * The controller supplies its existing management authority, authenticated owner and capabilities;
 * they remain caller-owned, including capability revocation and closure.
 * Only pairing, Bestie management, the explicitly selected foreground group and Bestie build-time UI
 * resources are installed, never ordinary coding RPC, sessions, SSE, report listeners, schedulers or
 * provider integrations. No module discovery, shutdown hook, browser opening or background inference
 * is performed.
 */
public final class BestieManagementHttpServer implements AutoCloseable {
    private final String host;
    private final int requestedPort;
    private final WebEndpointDispatcher dispatcher;
    private Instance<?> foregroundLookup;
    private final AtomicInteger actualPort = new AtomicInteger();
    private final ReentrantLock lifecycle = new ReentrantLock();
    private JreHttpServer server;
    private ExecutorService executor;
    private boolean closed;

    /**
     * @param host explicit loopback literal: 127.0.0.1, ::1 or [::1]; hostnames and wildcard binds are rejected
     * @param port listener port, or zero to select an ephemeral port on start
     * @param management controller-owned management ports; this listener creates no service authorities
     * @param owner controller-selected owner, never derived from HTTP input
     * @param capabilities controller-owned capability store, also used by the pairing endpoint
     * @param resources packaged Bestie UI, with no fallback to ordinary YCA assets
     */
    public BestieManagementHttpServer(
            final String host,
            final int port,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final BestieAccessCapabilities capabilities,
            final BestieUiResources resources,
            final JsonMapper mapper) {
        this(host, port, management, owner, capabilities, resources, List.of(), mapper);
    }

    public BestieManagementHttpServer(
            final String host,
            final int port,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final BestieAccessCapabilities capabilities,
            final BestieUiResources resources,
            final List<Endpoint> foregroundEndpoints,
            final JsonMapper mapper) {
        this(host, port, management, owner, capabilities, resources, foregroundEndpoints, mapper, null, null);
    }

    private BestieManagementHttpServer(
            final String host,
            final int port,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final BestieAccessCapabilities capabilities,
            final BestieUiResources resources,
            final List<Endpoint> foregroundEndpoints,
            final JsonMapper mapper,
            final Supplier<BestieConfigurationService> configuration,
            final Supplier<Path> ownerHome) {
        if (host == null || !Set.of("127.0.0.1", "::1", "[::1]").contains(host)) {
            throw new IllegalArgumentException("Bestie management requires an explicit loopback literal binding");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid Bestie management port");
        }
        this.host = host;
        requestedPort = port;
        final var endpoints = new ArrayList<Endpoint>(foregroundEndpoints);
        Objects.requireNonNull(capabilities);
        endpoints.addAll(new BestieManagementEndpoints(
                        Objects.requireNonNull(management),
                        Objects.requireNonNull(owner),
                        mapper,
                        configuration,
                        capabilities::permits,
                        capabilities::revoke,
                        ownerHome)
                .endpoints());
        endpoints.addAll(Objects.requireNonNull(resources).managementEndpoints());
        final var security = new BestieWebSecurity(capabilities, endpoints, mapper);
        dispatcher = new WebEndpointDispatcher(security.endpoints(), host, Optional.of(security), actualPort::get);
    }

    /**
     * Mount only the declarative foreground group. Metadata is inspected before any endpoint is
     * instantiated, so ordinary RPC/session/SSE endpoints and their dependencies remain untouched.
     * The listener retains the managed lookup until its HTTP exchanges have been stopped.
     */
    public static BestieManagementHttpServer managed(
            final String host,
            final int port,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final BestieAccessCapabilities capabilities,
            final BestieUiResources resources,
            final RuntimeContainer container,
            final JsonMapper mapper) {
        // Validate binding before looking up anything, just like explicit embedding.
        if (host == null || !Set.of("127.0.0.1", "::1", "[::1]").contains(host) || port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid Bestie management binding");
        }
        final var group = container.getBeans().getBeans().values().stream()
                .flatMap(List::stream)
                .filter(bean -> BestieForegroundEndpoints.ENDPOINT_GROUP.equals(
                        bean.data().get(BestieForegroundEndpoints.ENDPOINT_GROUP_KEY)))
                .toList();
        if (group.size() != 1) {
            throw new IllegalStateException("Expected exactly one Bestie foreground endpoint, got " + group.size());
        }
        final var bean = group.getFirst();
        if (!(bean.type() instanceof Class<?> type) || !Endpoint.class.isAssignableFrom(type)) {
            throw new IllegalStateException("Bestie foreground group contains a non-endpoint bean");
        }
        // Generated endpoints can share a raw type. Use the public scope lookup for the selected
        // bean rather than a type lookup (ambiguous) or lookups(Endpoint.class) (mount-all).
        final var lookup = container
                .getContexts()
                .findContext(bean.scope())
                .orElseThrow(() -> new IllegalStateException("Missing Bestie endpoint scope"))
                .getOrCreate(container, bean);
        try {
            final var listener = new BestieManagementHttpServer(
                    host,
                    port,
                    management,
                    owner,
                    capabilities,
                    resources,
                    List.of((Endpoint) lookup.instance()),
                    mapper,
                    () -> {
                        try (final var configuration = container.lookup(BestieConfigurationService.class)) {
                            return configuration.instance();
                        }
                    },
                    () -> {
                        try (final var profile = container.lookup(BestieProductProfile.class)) {
                            return profile.instance().home();
                        }
                    });
            listener.foregroundLookup = lookup;
            return listener;
        } catch (final RuntimeException | Error failure) {
            try {
                lookup.close();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Starts once, non-blocking; repeated starts while running are harmless. Closed/failed instances cannot restart. */
    public void start() {
        lifecycle.lock();
        try {
            if (closed) {
                throw new IllegalStateException("Bestie management listener is closed");
            }
            if (server != null) {
                return;
            }
            executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                server = new JreHttpServer(
                        new JreHttpServerConfiguration(host, requestedPort, true, executor), List.of(dispatcher));
                // Publish the bound port before accepting any request, including with port zero.
                actualPort.set(server.port());
                server.start();
            } catch (final RuntimeException | Error failure) {
                closed = true;
                try {
                    release();
                } catch (final RuntimeException | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /** Actual bound port; available only between successful start and close. */
    public int port() {
        lifecycle.lock();
        try {
            if (closed || server == null) {
                throw new IllegalStateException("Bestie management listener is not running");
            }
            return actualPort.get();
        } finally {
            lifecycle.unlock();
        }
    }

    /** Idempotent, including before start. Stops only this listener; caller-owned authorities remain untouched. */
    @Override
    public void close() {
        lifecycle.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            release();
        } finally {
            lifecycle.unlock();
        }
    }

    private void release() {
        actualPort.set(0); // fail closed while the listener drains
        try {
            if (server != null) {
                server.close();
            }
        } finally {
            server = null;
            try {
                if (executor != null) {
                    executor.shutdownNow();
                    executor = null;
                }
            } finally {
                if (foregroundLookup != null) {
                    final var lookup = foregroundLookup;
                    foregroundLookup = null;
                    lookup.close();
                }
            }
        }
    }
}
