/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.cli.BestieConfigExportCommand;
import io.yupiik.ia.agent.bestie.cli.BestieConfigImportCommand;
import io.yupiik.ia.agent.bestie.cli.BestieConfigWizardCommand;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieConfigCommandsTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path home;

    @Test
    void exportAndImportShareRevisionSafetyWithoutMaterializingInheritedSecrets() throws Exception {
        final var base = home.resolve("base.json");
        final var inherited = "{\"provider\":{\"apiKey\":\"inherited-secret\",\"model\":\"base-model\"}}";
        Files.writeString(base, inherited);
        final var bestie = home.resolve("bestie");
        final var service =
                support.service(new BestieProductProfile(home, base, bestie, bestie.resolve("configuration.json")));
        final var export = capture(new BestieConfigExportCommand(
                new BestieConfigExportCommand.Conf(), service, streams.stdout(), support.mapper()));
        assertFalse(export.contains("inherited-secret"));
        final var document = BestieConfigurationDocument.parse(support.mapper(), export);
        assertEquals(Map.of(), document.get("overlay"));
        final var file = home.resolve("edited.json");
        Files.writeString(
                file,
                "{\"expectedRevision\":\"" + document.get("expectedRevision") + "\",\"overlay\":{\"mode\":\"PLAN\"}}");
        final var command = new BestieConfigImportCommand(
                new BestieConfigImportCommand.Conf(
                        file.toString(), document.get("expectedRevision").toString(), "owner-import"),
                service,
                streams.stdout(),
                support.mapper());
        final var first = BestieConfigurationDocument.parse(support.mapper(), capture(command));
        assertEquals(first, BestieConfigurationDocument.parse(support.mapper(), capture(command)));
        assertEquals("PLAN", service.resolve().overlay().get("mode"));
        assertEquals(inherited, Files.readString(base));
        assertFalse(Files.readString(bestie.resolve("configuration.json")).contains("inherited-secret"));
        assertThrows(
                IllegalStateException.class,
                () -> new BestieConfigImportCommand(
                                new BestieConfigImportCommand.Conf(
                                        file.toString(),
                                        document.get("expectedRevision").toString(),
                                        "different-request"),
                                service,
                                streams.stdout(),
                                support.mapper())
                        .run());
    }

    @Test
    void importRequiresExplicitFileRevisionAndBoundedRegularInput() throws Exception {
        final var bestie = home.resolve("bestie");
        final var service = support.service(new BestieProductProfile(
                home, home.resolve("base.json"), bestie, bestie.resolve("configuration.json")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieConfigImportCommand(
                                new BestieConfigImportCommand.Conf(null, null, null),
                                service,
                                streams.stdout(),
                                support.mapper())
                        .run());
        final var input = home.resolve("input.json");
        Files.writeString(input, "{}");
        final var link = home.resolve("link.json");
        Files.createSymbolicLink(link, input);
        assertThrows(
                IllegalArgumentException.class,
                () -> new BestieConfigImportCommand(
                                new BestieConfigImportCommand.Conf(
                                        link.toString(),
                                        service.resolve().snapshot().revision(),
                                        "request"),
                                service,
                                streams.stdout(),
                                support.mapper())
                        .run());
        assertFalse(Files.exists(bestie));
    }

    private String capture(final Runnable action) {
        return streams.capture(action).strip();
    }

    @Test
    void wizardRequiresApprovalAndDoesNotCopySecretsOrProviderDefaults() throws Exception {
        final var base = home.resolve("base.json");
        final var bestie = home.resolve("bestie");
        final var overlay = bestie.resolve("configuration.json");
        final var profile = new BestieProductProfile(home, base, bestie, overlay);
        final var inherited = """
                {"provider":{"defaultProvider":"codex-yupiik","providers":[
                  {"id":"codex-yupiik","model":"test-model","apiKey":"inherited-secret"}
                ]}}
                """;
        Files.writeString(base, inherited);
        final var service = support.service(profile);
        final var command = new BestieConfigWizardCommand(
                new BestieConfigWizardCommand.Conf(), service, profile, streams.stdout(), support.mapper());
        final var declined = new ArrayDeque<>(List.of("", "ignore", "keep", ""));
        final var preview = capture(() -> command.runInteractive(declined::poll));
        assertTrue(preview.contains("bestie.providerOverrides.codex-yupiik.enforceCostBudget = false"));
        assertFalse(preview.contains("inherited-secret"));
        assertFalse(Files.exists(overlay));
        final var cancelled = new ArrayDeque<>(List.of("", "ignore", "keep"));
        assertTrue(capture(() -> command.runInteractive(cancelled::poll)).contains("Cancelled"));
        assertFalse(Files.exists(overlay));
        final var approved = new ArrayDeque<>(List.of("", "ignore", "keep", "yes"));
        assertTrue(capture(() -> command.runInteractive(approved::poll)).contains("Saved"));
        assertFalse(service.resolve().settings().enforcesCostBudget("codex-yupiik"));
        assertFalse(service.resolve().overlay().containsKey("provider"));
        assertEquals(inherited, Files.readString(base));
    }

    @Test
    void wizardConfiguresReviewWithoutChangingInheritedCapsOrConcurrency() throws Exception {
        final var base = home.resolve("base.json");
        final var bestie = home.resolve("bestie");
        final var overlay = bestie.resolve("configuration.json");
        final var profile = new BestieProductProfile(home, base, bestie, overlay);
        Files.writeString(base, """
                {"provider":{"defaultProvider":"codex-yupiik","providers":[{
                  "id":"codex-yupiik","model":"test-model","api":"CODEX",
                  "baseUrl":"https://example.test/codex/responses","timeoutSeconds":300,
                  "contextWindow":200000,"outputTokens":64000,"maxConcurrent":4
                }]}}
                """);
        Files.createDirectory(bestie);
        Files.writeString(overlay, """
                {"bestie":{
                  "dataPolicies":{"local":{"allowedModelRefs":["$codex-yupiik/test-model"]}},
                  "learning":{"sources":{"local":{"path":"/private","dataPolicy":"local"}}}
                }}
                """);
        final var service = support.service(profile);
        final var command = new BestieConfigWizardCommand(
                new BestieConfigWizardCommand.Conf(), service, profile, streams.stdout(), support.mapper());
        final var inputs = new ArrayDeque<>(List.of("", "ignore", "review", "", "", "", "", "", "", "", "yes"));
        final var output = capture(() -> command.runInteractive(inputs::poll));
        assertTrue(output.contains("Saved"), output);
        final var resolved = service.resolve();
        assertFalse(resolved.overlay().containsKey("provider"));
        assertTrue(resolved.settings().learning().enabled());
        assertEquals("$codex-yupiik/test-model", resolved.settings().learning().modelRef());
        assertEquals(16, resolved.settings().learning().limits().maxAttempts().intValue());
        assertTrue(resolved.settings().learning().sources().containsKey("local"));
    }
}
