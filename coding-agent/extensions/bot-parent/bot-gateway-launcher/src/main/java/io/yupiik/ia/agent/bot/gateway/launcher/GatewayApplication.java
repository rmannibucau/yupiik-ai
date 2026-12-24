/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bot.gateway.launcher;

import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.main.Awaiter;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.ia.agent.bot.gateway.ProviderServicesGateway;
import io.yupiik.ia.agent.bot.gateway.transport.GatewayTransport;
import io.yupiik.ia.agent.github.execution.RestrictedServicesGateway;
import java.util.logging.Logger;

/** The sole Start/Awaiter lifecycle in the isolated artifact; never a CLI command. */
@ApplicationScoped
public class GatewayApplication implements Awaiter {
    private static final Logger LOGGER = Logger.getLogger(GatewayApplication.class.getName());

    private final RuntimeContainer container;
    private final Configuration configuration;
    private final GatewaySettings settings;
    private Instance<?> gateway;
    private Runnable await = () -> {};
    private boolean failed;

    public GatewayApplication(
            final RuntimeContainer container, final Configuration configuration, final GatewaySettings settings) {
        this.container = container;
        this.configuration = configuration;
        this.settings = settings;
    }

    public void start() {
        try {
            settings.load();
            if (settings.check()) {
                // Does not resolve either gateway bean, bind a port, read provider credentials or forward traffic.
                final var context = GatewayTransport.tls(
                        settings.keyStore(),
                        settings.serverName(),
                        configuration.get(settings.passwordEnv()).orElse(null));
                GatewayTransport.check(context, settings.serverName(), settings.port());
            } else if (settings.provider()) {
                final var instance = container.lookup(ProviderServicesGateway.class);
                gateway = instance;
                await = instance.instance()::await;
            } else {
                final var instance = container.lookup(RestrictedServicesGateway.class);
                gateway = instance;
                await = instance.instance()::await;
            }
        } catch (final Exception unavailable) {
            // Defer exit to Awaiter: Launcher must finish installing its shutdown hook first.
            // No exception details: JSON, paths, URLs and transport failures can contain secrets.
            failed = true;
            close();
        }
    }

    @Override
    public void await() {
        if (failed) {
            if (!settings.check()) {
                LOGGER.severe("Services gateway unavailable");
            }
            System.exit(1);
            return;
        }
        await.run();
    }

    @Destroy
    public void close() {
        final var instance = gateway;
        gateway = null;
        if (instance != null) {
            instance.close();
        }
    }
}
