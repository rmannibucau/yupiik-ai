/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

@DefaultScoped
@Command(
        name = {"bestie", "config", "import"},
        description =
                "Import an owner-supplied overlay/export file using expected revision, durable intent and idempotency."
                        + " Never rewrites the inherited YCA base or activates work.")
public class BestieConfigImportCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieConfigurationService service;
    private final JsonMapper mapper;

    public BestieConfigImportCommand(
            final Conf options,
            final BestieConfigurationService service,
            final Stdout stdout,
            final JsonMapper mapper) {
        this.mapper = mapper;
        this.stdout = stdout;
        this.options = options;
        this.service = service;
    }

    @RootConfiguration("bestie.config.import")
    public record Conf(
            @Property(
                    value = "file",
                    documentation = "Explicit owner-selected local JSON file; no model-supplied paths.")
            String file,

            @Property(
                    value = "expected-revision",
                    documentation = "Expected effective configuration revision from export/inspection.")
            String expectedRevision,

            @Property(
                    value = "request-id",
                    documentation = "Optional stable mutation idempotency key; reuse only for exactly the same import.")
            String requestId) {}

    @Override
    public void run() {
        if (options.file() == null || options.expectedRevision() == null) {
            throw new IllegalArgumentException("config import requires --file and --expected-revision");
        }
        final var path = Path.of(options.file()).toAbsolutePath().normalize();
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(path) > BestieConfigurationDocument.MAX_BYTES) {
                throw new IllegalArgumentException("Import requires a bounded regular non-symlink JSON file");
            }
            final byte[] bytes;
            try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(BestieConfigurationDocument.MAX_BYTES + 1);
            }
            if (bytes.length > BestieConfigurationDocument.MAX_BYTES) {
                throw new IllegalArgumentException("Configuration import exceeds its size bound");
            }
            final var document = BestieConfigurationDocument.parse(mapper, new String(bytes, StandardCharsets.UTF_8));
            final var exported = document.containsKey("overlay") && document.containsKey("expectedRevision");
            if (exported && !options.expectedRevision().equals(document.get("expectedRevision"))) {
                throw new IllegalArgumentException("Export envelope and expected revision disagree");
            }
            final var overlay = exported ? BestieConfigurationDocument.object(document.get("overlay")) : document;
            final var saved = service.importOverlay(
                    options.requestId() == null ? UUID.randomUUID().toString() : options.requestId(),
                    options.expectedRevision(),
                    mapper.toString(overlay));
            stdout.stream()
                    .println(mapper.toString(Map.of(
                            "revision",
                            saved.revision(),
                            "baseHash",
                            saved.baseHash(),
                            "overlayHash",
                            saved.overlayHash(),
                            "activation",
                            "unchanged")));
        } catch (final IOException failure) {
            throw new UncheckedIOException("Cannot read owner-selected configuration import", failure);
        }
    }
}
