/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.bestie.cli.BestieCommands;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationSource;
import io.yupiik.ia.agent.core.wiring.YcaPrefixShortcutConfigurationSource;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/** Mandatory values and their pre-overlay bootstrap authority share one container-owned instance. */
@ApplicationScoped
@Order(Integer.MIN_VALUE)
public class BestieRuntimeConstraintConfigurationSource implements ConfigurationSource {
    private final ReentrantLock lock = new ReentrantLock();
    private final ArgsConfigSource args;
    private final Optional<Args> invocation;
    private volatile Captured captured;

    public BestieRuntimeConstraintConfigurationSource(final ArgsConfigSource args, final Optional<Args> invocation) {
        this.args = Objects.requireNonNull(args, "args");
        this.invocation = Objects.requireNonNull(invocation, "invocation");
    }

    /** Inert subclass-proxy construction only. */
    protected BestieRuntimeConstraintConfigurationSource() {
        args = null;
        invocation = null;
    }

    public void register(@OnEvent @Order(Integer.MIN_VALUE) final ConfigurationRegistration registration) {
        lock.lock();
        try {
            if (captured != null) {
                throw new IllegalStateException("Bestie configuration already registered");
            }
            final var aliases = new YcaPrefixShortcutConfigurationSource(args);
            final Configuration bootstrap = key -> Optional.ofNullable(aliases.get(key))
                    .or(() -> registration.configuration().get(key));
            // Only source infrastructure reads this pre-overlay view. Never resolve a merged typed root here.
            final var profile = BestieProductProfile.resolve(bootstrap);
            captured = new Captured(
                    profile,
                    invocation.map(BestieCommands::isWorker).orElse(false),
                    BestieConfigurationSource.encodeStringList(
                            "skills.roots",
                            List.of(profile.home().resolve("skills").toString())));
        } finally {
            lock.unlock();
        }
    }

    public BestieProductProfile profile() {
        return initialized().profile();
    }

    public boolean worker() {
        return initialized().worker();
    }

    @Override
    public String get(final String key) {
        final var state = captured;
        if (state == null) {
            return null;
        }
        if (state.worker()
                && (key.equals("yca.tools.custom.length")
                        || key.equals("yca.tools.custom.size")
                        || key.equals("tools.custom.length")
                        || key.equals("tools.custom.size"))) {
            return "0";
        }
        if (state.worker() && (key.startsWith("yca.tools.custom") || key.startsWith("tools.custom"))) {
            return "";
        }
        if (state.worker() && telemetry(key)) {
            return workerTelemetry(key);
        }
        return switch (key) {
            case "yca.storageHome", "yca.storage.home" -> state.profile().home().toString();
            case "yca.configuration.json" -> state.profile().baseConfiguration().toString();
            // ContextManager uses the global policy when deciding whether to launch speculation.
            case "yca.compaction.speculative.policy" -> "off";
            case "yca.memory.enabled",
                    "yca.memory.compactEnabled",
                    "yca.memory.automaticExtractionEnabled",
                    "yca.configuration.project.enabled",
                    "yca.logging.auto",
                    "yca.sessions.startupCleanup",
                    "yca.interactiveLogin.enabled" -> "false";
            case "yca.memory.projectMemoryRoot" ->
                state.profile().home().resolve("memory/projects").toString();
            case "yca.skills.exclusiveRoots" -> "true";
            case "yca.skills.roots" -> state.skillRoots();
            default -> null;
        };
    }

    private Captured initialized() {
        final var state = captured;
        if (state == null) {
            throw new IllegalStateException("Bestie configuration registration has not completed");
        }
        return state;
    }

    private boolean telemetry(final String key) {
        return key.startsWith("otel.") || key.startsWith("yca.opentelemetry.");
    }

    private String workerTelemetry(final String key) {
        // Mask credentials and collector addresses, not just the enabled flag.
        return switch (key) {
            case "otel.sdk.disabled" -> "true";
            case "yca.opentelemetry.enabled" -> "false";
            case "otel.service.name" -> "bestie-worker";
            case "otel.exporter.otlp.endpoint" -> "http://localhost:4318";
            case "otel.exporter.otlp.protocol" -> "http/json";
            case "otel.exporter.otlp.compression" -> "gzip";
            case "otel.exporter.otlp.timeout" -> "10000";
            case "otel.exporter.otlp.traces.timeout",
                    "otel.exporter.otlp.logs.timeout",
                    "otel.exporter.otlp.metrics.timeout" -> "0";
            case "otel.bsp.schedule.delay", "otel.exporter.otlp.yca.retry.max.delay" -> "5000";
            case "otel.bsp.max.queue.size", "otel.blrp.max.queue.size" -> "2048";
            case "otel.bsp.max.export.batch.size", "otel.blrp.max.export.batch.size" -> "512";
            case "otel.bsp.export.timeout",
                    "otel.blrp.export.timeout",
                    "otel.metric.export.timeout",
                    "otel.exporter.otlp.yca.export.deadline" -> "30000";
            case "otel.blrp.schedule.delay" -> "1000";
            case "otel.metric.export.interval" -> "60000";
            case "otel.exporter.otlp.yca.queue.items" -> "256";
            case "otel.exporter.otlp.yca.queue.bytes" -> "8388608";
            case "otel.exporter.otlp.yca.max.payload.bytes" -> "1048576";
            case "otel.exporter.otlp.yca.max.inflight" -> "3";
            case "otel.exporter.otlp.yca.max.attempts" -> "4";
            case "otel.exporter.otlp.yca.retry.initial.delay" -> "200";
            case "otel.exporter.otlp.yca.close.timeout" -> "2000";
            default -> "";
        };
    }

    private record Captured(BestieProductProfile profile, boolean worker, String skillRoots) {}
}
