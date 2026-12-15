/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationSource;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Class-proxied loader: injecting this service never constructs the mapper during source registration. */
@ApplicationScoped
public class BestieMergedConfiguration {
    private final ReentrantLock lock = new ReentrantLock();
    private final JsonMapper mapper;
    private final BestieRuntimeConstraintConfigurationSource constraints;
    private ConfigurationSource source;
    private Map<String, Object> document;

    public BestieMergedConfiguration(
            final JsonMapper mapper, final BestieRuntimeConstraintConfigurationSource constraints) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.constraints = Objects.requireNonNull(constraints, "constraints");
    }

    /** Inert subclass-proxy construction only. */
    protected BestieMergedConfiguration() {
        mapper = null;
        constraints = null;
    }

    public String get(final String key) {
        lock.lock();
        try {
            if (source == null) {
                final var selected = constraints.profile();
                final var documents = BestieConfigurationService.readDocuments(selected);
                final var base = documents.base();
                final var overlay = documents.overlay();
                final var baseDocument =
                        base == null ? Map.<String, Object>of() : BestieConfigurationDocument.parseBase(mapper, base);
                final var overlayDocument =
                        overlay == null ? Map.<String, Object>of() : BestieConfigurationDocument.parse(mapper, overlay);
                final var merged = new BestieConfigurationMerger().merge(baseDocument, overlayDocument);
                final var values = new BestieConfigurationSource(merged, mapper);
                final var scratchDocument =
                        new BestieConfigurationSource(overlayDocument, mapper).get("yca.bestie.execution.tempRoot")
                                        == null
                                ? selected.baseConfiguration()
                                : selected.overlay();
                source = requested -> {
                    final var value = values.get(requested);
                    if (requested.equals("yca.bestie.execution.tempRoot")) {
                        if (value == null) {
                            return "/tmp/yca-work-bestie";
                        }
                        final var path = Path.of(value);
                        return (path.isAbsolute()
                                        ? path
                                        : scratchDocument.getParent().resolve(path))
                                .normalize()
                                .toString();
                    }
                    return value;
                };
                document = merged;
            }
            return source.get(key);
        } finally {
            lock.unlock();
        }
    }

    /** The same immutable document already used by the configuration source for this invocation. */
    public Map<String, Object> loadedDocument() {
        lock.lock();
        try {
            if (document == null) {
                throw new IllegalStateException("Bestie configuration has not been loaded");
            }
            return document;
        } finally {
            lock.unlock();
        }
    }
}
