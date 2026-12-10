/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.location;

import static java.nio.charset.StandardCharsets.US_ASCII;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieReportViewer;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** Test-only report listener host, NOT a task workload, worker or backend launcher. */
public final class ReportLocationProcessFixture {
    private ReportLocationProcessFixture() {}

    @SuppressWarnings("try") // Exercise listener closure while its host JVM is still alive.
    public static void main(final String[] args) throws Exception {
        final var home = Path.of(args[0]);
        final var clock = new ArtifactTestSupport.MutableClock();
        // Normal production discovery, without instantiating unrelated application/model codecs in
        // every short-lived child. Keep the real report codecs, parser and viewer security path.
        try (final var mapper = TestJsonMappers.forModels(
                        key -> Optional.empty(),
                        ReportService.Context.class,
                        ReportService.Metadata.class,
                        ReportService.Reference.class,
                        ReportService.Index.class,
                        ReportService.IndexEntry.class);
                final var commands = new BufferedReader(new InputStreamReader(System.in, US_ASCII));
                final var viewer = new BestieReportViewer(
                        new ReportHttpService.Configuration(true, "127.0.0.1", 0, null, args[1]),
                        new ReportService(
                                new BestieJournal(home.resolve("state/journal")),
                                mapper,
                                clock,
                                new StaticReportSanitizer(value -> !value.contains("owner-secret")),
                                new ReportService.Policy(4096, 5, 1048576, 20, 1000, "v1"),
                                ArtifactTestSupport.budget(),
                                home),
                        mapper,
                        new BestieManagement.Owner("local-owner"),
                        resources(),
                        clock)) {
            emit(
                    mapper,
                    Map.of(
                            "state",
                            "constructed",
                            "pid",
                            ProcessHandle.current().pid()));
            // A finite command protocol; the parent bounds every response and closes stdin in finally.
            for (var count = 0; count < 16; count++) {
                final var command = commands.readLine();
                if (command == null || command.equals("EXIT")) {
                    return;
                }
                switch (command) {
                    case "START" -> {
                        viewer.start(new ViewerLocationAuthority(home));
                        emit(
                                mapper,
                                Map.of(
                                        "state",
                                        "started",
                                        "url",
                                        viewer.location(args[2]).viewerUrl()));
                    }
                    case "PAIR" -> emit(mapper, Map.of("state", "pairing", "credential", viewer.createPairing()));
                    case "CLOSE" -> {
                        viewer.close();
                        emit(mapper, Map.of("state", "closed"));
                    }
                    case "CRASH" -> {
                        // An actual abrupt exit: no shutdown hooks, resource close or metadata cleanup.
                        Runtime.getRuntime().halt(23);
                    }
                    default -> throw new IllegalArgumentException("Unknown fixture control command");
                }
            }
            throw new IllegalStateException("Fixture control command bound exceeded");
        }
    }

    private static void emit(final JsonMapper mapper, final Map<String, ?> message) {
        System.out.println(mapper.toString(message));
        System.out.flush();
    }

    public static BestieUiResources resources() {
        return new BestieUiResources(new ClassLoader() {
            @Override
            public InputStream getResourceAsStream(final String name) {
                return name.startsWith("META-INF/bestie/ui/")
                        ? new ByteArrayInputStream("<!doctype html><title>Viewer</title>".getBytes(US_ASCII))
                        : null;
            }
        });
    }
}
