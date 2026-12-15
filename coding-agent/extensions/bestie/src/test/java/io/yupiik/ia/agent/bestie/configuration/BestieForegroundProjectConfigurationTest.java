/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieForegroundProjectConfigurationTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void mergesTrustedSettingsButDoesNotInheritAnOptInWhenAProjectIsReplaced() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), document("""
                "foreground":{"dataPolicy":"local","defaultProject":"work"},
                "projects":{"work":{"path":"work","foreground":true},"task":{"path":"task","foreground":true}}
                """));
        final var service = service();
        final var original = service.resolve();
        assertFalse(original.settings().foreground().allowCustomProjectDir());
        service.importOverlay(original.snapshot().revision(), """
                {"bestie":{"foreground":{"allowCustomProjectDir":true},"projects":{"task":{"path":"other"}}}}
                """);
        final var settings = service.resolve().settings();
        assertEquals("work", settings.foreground().defaultProject());
        assertEquals("local", settings.foreground().dataPolicy());
        assertTrue(settings.foreground().allowCustomProjectDir());
        assertTrue(settings.projects().get("work").foreground());
        assertFalse(settings.projects().get("task").foreground());
        assertEquals("other", settings.projects().get("task").path());
        assertThrows(
                IllegalArgumentException.class,
                () -> service.importOverlay(service.resolve().snapshot().revision(), """
                {"bestie":{"inheritance":{"removeProjectIds":["work"]}}}
                """));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"foreground\":null",
                "\"foreground\":{}",
                "\"foreground\":{\"dataPolicy\":\"missing\"}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"defaultProject\":\"missing\"}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"defaultProject\":null}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"defaultProject\":\"../work\"}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"defaultProject\":\"task\"},\"projects\":{\"task\":{\"path\":\".\"}}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"allowCustomProjectDir\":\"true\"}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"allowCustomProjectDir\":null}",
                "\"foreground\":{\"dataPolicy\":\"local\",\"unknown\":true}",
                "\"projects\":{\"work\":{\"foreground\":true}}",
                "\"projects\":{\"work\":{\"path\":\" \",\"foreground\":true}}",
                "\"projects\":{\"work\":{\"path\":\".\",\"foreground\":1}}",
                "\"projects\":{\"work\":{\"path\":\".\",\"unknown\":true}}"
            })
    void rejectsInvalidSettingsInBaseAndOverlay(final String bestie) throws Exception {
        final var service = service();
        final var revision = service.resolve().snapshot().revision();
        final var candidate = document(bestie);
        assertThrows(IllegalArgumentException.class, () -> service.importOverlay(revision, candidate));
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
        Files.writeString(directory.resolve("configuration.json"), candidate);
        assertThrows(IllegalArgumentException.class, service::resolve);
    }

    @Test
    void repositoryFileCannotSetForegroundAuthority() throws Exception {
        final var project = Files.writeString(directory.resolve("project.json"), document("""
                "foreground":{"dataPolicy":"local","allowCustomProjectDir":true}
                """));
        assertThrows(IllegalArgumentException.class, () -> service().resolve(project));
    }

    private String document(final String bestie) {
        return "{\"bestie\":{\"dataPolicies\":{\"local\":{\"allowedModelRefs\":[\"$provider/model\"]}}," + bestie
                + "}}";
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }
}
