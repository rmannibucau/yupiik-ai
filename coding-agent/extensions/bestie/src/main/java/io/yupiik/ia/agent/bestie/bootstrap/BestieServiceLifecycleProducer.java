/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieServiceConfiguration;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceCommandRunner;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceInstaller;
import io.yupiik.ia.agent.bestie.service.ServiceLifecycle;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.core.wiring.YcaPrefixShortcutConfigurationSource;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Objects;
import java.util.Optional;

/** Explicit service commands only: no worker, provider, coordinator or manager lookup at startup. */
@ApplicationScoped
public class BestieServiceLifecycleProducer {
    private BestieServiceConfiguration settings;
    private BestieServiceConfiguration.Locations locations;

    /** Capture launcher authority before the owner-document source is registered. */
    public void capture(
            @OnEvent @Order(Integer.MIN_VALUE) final ConfigurationRegistration registration,
            final ArgsConfigSource args) {
        final var aliases = new YcaPrefixShortcutConfigurationSource(args);
        final Configuration trusted = key -> Optional.ofNullable(aliases.get(key))
                .or(() -> registration.configuration().get(key));
        settings = BestieServiceConfiguration.resolve(trusted);
        locations = BestieServiceConfiguration.Locations.resolve(trusted);
    }

    @Bean
    @ApplicationScoped
    public BestieServiceConfiguration serviceConfiguration() {
        return Objects.requireNonNull(settings, "Trusted service settings not captured");
    }

    @Bean
    @ApplicationScoped
    public BestieServiceConfiguration.Locations serviceLocations() {
        return Objects.requireNonNull(locations, "Trusted service locations not captured");
    }

    @Bean
    @ApplicationScoped
    public ServiceCommandRunner.Transport serviceTransport() {
        return new ServiceCommandRunner.LocalTransport();
    }

    @Bean
    @ApplicationScoped
    public ServiceLifecycle.CommandRunner serviceRunner(
            final BestieServiceConfiguration configuration,
            final BestieServiceConfiguration.Locations locations,
            final ServiceCommandRunner.Transport transport) {
        final var environment = new HashMap<String, String>();
        environment.put("HOME", locations.requiredUserHome().toString());
        environment.put("LANG", "C");
        environment.put("SYSTEMD_PAGER", "cat");
        environment.put("SYSTEMD_COLORS", "0");
        if (configuration.runtimeDirectory() != null) {
            environment.put("XDG_RUNTIME_DIR", configuration.runtimeDirectory().toString());
        }
        if (configuration.busAddress() != null) {
            environment.put("DBUS_SESSION_BUS_ADDRESS", configuration.busAddress());
        }
        return new ServiceCommandRunner(
                unitDirectory(configuration, locations),
                transport,
                environment,
                configuration.commandTimeout(),
                configuration.reapTimeout(),
                configuration.maxOutputBytes());
    }

    @Bean
    @ApplicationScoped
    public ServiceAdmissionGate serviceAdmissionGate(
            final BestieProductProfile profile, final BestieJournal journal, final JsonMapper mapper) {
        return new ServiceAdmissionGate(profile.home(), journal, mapper);
    }

    @Bean
    @ApplicationScoped
    public ServiceControlClient serviceControlClient(final ServiceAdmissionGate gate) {
        return new ServiceControlClient(gate);
    }

    @Bean
    @ApplicationScoped
    public ServiceLifecycle.DrainController serviceDrain(final ServiceControlClient client) {
        return client;
    }

    @Bean
    @ApplicationScoped
    public ServiceLifecycle.HealthProbe serviceHealth(final ServiceControlClient client) {
        return client;
    }

    @Bean
    @ApplicationScoped
    public ServiceLifecycle serviceLifecycle(
            final BestieServiceConfiguration configuration,
            final BestieServiceConfiguration.Locations locations,
            final BestieProductProfile profile,
            final ServiceInstaller installer,
            final ServiceLifecycle.CommandRunner runner,
            final ServiceLifecycle.DrainController drain,
            final ServiceLifecycle.HealthProbe health,
            final ServiceAdmissionGate gate,
            final BestieActivityOwners owners) {
        return new ServiceLifecycle(
                unitDirectory(configuration, locations),
                profile.home(),
                installer,
                runner,
                drain,
                health,
                owners::observedService,
                () -> {
                    final var receipt = gate.state();
                    gate.resume(receipt.revision(), receipt.generation());
                });
    }

    private Path unitDirectory(
            final BestieServiceConfiguration configuration, final BestieServiceConfiguration.Locations locations) {
        return configuration.unitDirectory() == null
                ? locations.requiredUserHome().resolve(".config/systemd/user")
                : configuration.unitDirectory();
    }
}
