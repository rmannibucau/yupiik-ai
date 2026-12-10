/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bot.gateway.launcher;

import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bot.gateway.ProviderServicesGateway;
import io.yupiik.ia.agent.github.execution.RestrictedServicesGateway;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Settings factories only: gateway instances themselves are constructor-injected managed beans. */
@ApplicationScoped
public class GatewaySettings {
    private final Args args;
    private final JsonMapper json;
    private ProviderServicesGateway.Settings provider;
    private RestrictedServicesGateway.Settings restricted;

    public GatewaySettings(final Args args, final JsonMapper json) {
        this.args = args;
        this.json = json;
    }

    public void load() throws IOException {
        final var values = args.args();
        if (values.size() != 3
                || !("provider".equals(values.getFirst()) || "restricted".equals(values.getFirst()))
                || !("--config".equals(values.get(1)) || "--check".equals(values.get(1)))) {
            throw new IllegalArgumentException("Expected provider|restricted --config|--check file");
        }
        try (final var reader = Files.newBufferedReader(Path.of(values.get(2)))) {
            if (provider()) {
                provider = json.read(ProviderServicesGateway.Settings.class, reader);
            } else {
                restricted = json.read(RestrictedServicesGateway.Settings.class, reader);
            }
        }
        if (!check()) {
            // Dedicated process only, before the first managed gateway/HttpsServer lookup.
            System.setProperty("sun.net.httpserver.maxReqHeaders", "64");
            System.setProperty("sun.net.httpserver.maxReqHeaderSize", "16384");
            System.setProperty("jdk.httpserver.maxConnections", "8");
            System.setProperty("sun.net.httpserver.maxIdleConnections", "4");
            System.setProperty("sun.net.httpserver.maxReqTime", Integer.toString(timeoutSeconds()));
            System.setProperty("sun.net.httpserver.maxRspTime", Integer.toString(timeoutSeconds()));
        }
    }

    public boolean provider() {
        return !args.args().isEmpty() && "provider".equals(args.args().getFirst());
    }

    public boolean check() {
        return args.args().size() > 1 && "--check".equals(args.args().get(1));
    }

    public String keyStore() {
        return provider() ? provider.keyStore() : restricted.keyStore();
    }

    public String serverName() {
        return provider() ? provider.serverName() : restricted.serverName();
    }

    public String passwordEnv() {
        return provider() ? provider.keyStorePasswordEnv() : restricted.keyStorePasswordEnv();
    }

    public int port() {
        return provider() ? provider.port() : restricted.port();
    }

    private int timeoutSeconds() {
        return provider() ? provider.timeoutSeconds() : restricted.timeoutSeconds();
    }

    @Bean
    @DefaultScoped
    public ProviderServicesGateway.Settings providerSettings() {
        if (provider == null) {
            throw new IllegalStateException("Provider settings not loaded");
        }
        return provider;
    }

    @Bean
    @DefaultScoped
    public RestrictedServicesGateway.Settings restrictedSettings() {
        if (restricted == null) {
            throw new IllegalStateException("Restricted settings not loaded");
        }
        return restricted;
    }
}
