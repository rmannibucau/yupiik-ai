/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Real generated Fusion codecs and file resolution, without any frontend lookup or activation. */
class BestieForegroundModeConfigurationTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"PLAN,read", "BUILD,write_file"})
    void explicitModesResolveFromPersistedBaseBeforeFrontendLookup(final String mode, final String tool)
            throws Exception {
        final var text = document("\"foregroundMode\":\"" + mode + "\",\"foregroundTools\":[\"" + tool + "\"]");
        Files.writeString(directory.resolve("configuration.json"), text);
        final var resolved = service().resolve();
        assertEquals(AgentMode.valueOf(mode), resolved.settings().execution().foregroundMode());
        assertEquals(List.of(tool), resolved.settings().execution().foregroundTools());
        assertEquals(
                mode,
                object(object(resolved.effective().get("bestie")).get("execution"))
                        .get("foregroundMode"));
        assertEquals(text, Files.readString(directory.resolve("configuration.json")));
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PLAN", "BUILD"})
    void explicitModesPersistAndReloadWithoutGrantingTools(final String mode) throws Exception {
        final var service = service();
        final var saved = service.importOverlay(
                service.resolve().snapshot().revision(), document("\"foregroundMode\":\"" + mode + "\""));
        final var persisted = BestieConfigurationDocument.parse(
                support.mapper(), Files.readString(directory.resolve("bestie/configuration.json")));
        assertEquals(
                mode, object(object(persisted.get("bestie")).get("execution")).get("foregroundMode"));
        final var reloaded = service().resolve();
        assertEquals(saved.revision(), reloaded.snapshot().revision());
        assertEquals(AgentMode.valueOf(mode), reloaded.settings().execution().foregroundMode());
        assertEquals(List.of(), reloaded.settings().execution().foregroundTools());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"foregroundMode\":\"AUTO\"",
                "\"foregroundMode\":\"build\"",
                "\"foregroundMode\":\"\"",
                "\"foregroundMode\":null",
                "\"foregroundMode\":42",
                "\"foregroundMode\":true",
                "\"foregroundMode\":{}",
                "\"foregroundMode\":[]",
                "\"foregroundMode\":\"BUILD\",\"unknownExecutionField\":true",
                "\"foregroundMode\":\"PLAN\",\"foregroundTools\":[\"write_file\"]",
                "\"foregroundMode\":\"BUILD\",\"foregroundTools\":[\"bash\"]",
                "\"foregroundMode\":\"BUILD\",\"foregroundTools\":[\"read\",\"read\"]"
            })
    void invalidPersistedSettingsFailClosedAndCannotBeImported(final String execution) throws Exception {
        final var service = service();
        final var revision = service.resolve().snapshot().revision();
        final var candidate = document(execution);
        assertThrows(IllegalArgumentException.class, () -> service.importOverlay(revision, candidate));
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
        Files.writeString(directory.resolve("configuration.json"), candidate);
        assertThrows(IllegalArgumentException.class, () -> service().resolve());
        assertEquals(candidate, Files.readString(directory.resolve("configuration.json")));
    }

    private String document(final String execution) {
        return "{\"bestie\":{\"execution\":{" + execution + "}}}";
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
