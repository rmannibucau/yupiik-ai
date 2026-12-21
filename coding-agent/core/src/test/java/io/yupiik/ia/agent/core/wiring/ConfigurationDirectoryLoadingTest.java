/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.configuration.impl.MapConfigSource;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import io.yupiik.ia.agent.core.configuration.ConfigurationDirectory;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigurationDirectoryLoadingTest {
    @TempDir
    Path directory;

    @Test
    void ordersFragmentsAndMergesBeforeFlattening() throws IOException {
        write("10_last.sorted.yca.json", """
                {"yca":{"winner":"final","nested":{"second":"kept"},"list":[{"value":"new"}],"object":"scalar"}}
                """);
        write("configuration.json", """
                {"yca":{"winner":"base","nested":{"first":"kept"},"list":["old","removed"],"object":{"old":true}}}
                """);
        write("2_a.sorted.yca.json", "{}");
        write("02_b.sorted.yca.json", "{}");
        write("0_explicit.sorted.yca.json", "{}");
        write("+1_signed.sorted.yca.json", "{}");
        write("_empty.sorted.yca.json", "{}");
        write("99999999999999999999999999999_largest.sorted.yca.json", "{}");
        write("a.sorted.yca.json", "{}");
        write("b_misc.sorted.yca.json", "{}");
        write("unrelated.json", "invalid");
        write("wrong.sorted.yca.JSON", "invalid");
        Files.createDirectory(directory.resolve("subdir.sorted.yca.json"));
        write("subdir.sorted.yca.json/99_nested.sorted.yca.json", "invalid");

        assertEquals(
                List.of(
                        "configuration.json",
                        "+1_signed.sorted.yca.json",
                        "_empty.sorted.yca.json",
                        "a.sorted.yca.json",
                        "b_misc.sorted.yca.json",
                        "0_explicit.sorted.yca.json",
                        "02_b.sorted.yca.json",
                        "2_a.sorted.yca.json",
                        "10_last.sorted.yca.json",
                        "99999999999999999999999999999_largest.sorted.yca.json"),
                ConfigurationDirectory.files(directory).stream()
                        .map(path -> path.getFileName().toString())
                        .toList());
        final var source = source(directory);
        assertEquals("final", source.get("yca.winner"));
        assertEquals("kept", source.get("yca.nested.first"));
        assertEquals("kept", source.get("yca.nested.second"));
        assertEquals("new", source.get("yca.list.0.value"));
        assertNull(source.get("yca.list.1.value"));
        assertEquals("scalar", source.get("yca.object"));
        assertNull(source.get("yca.object.old"));
    }

    @Test
    void preservesProjectInheritanceAndTheSingleFileOverride() throws IOException {
        final var base = write("configuration.json", "{\"yca\":{\"ordinary\":\"base\"}}");
        write("0_override.sorted.yca.json", "{\"yca\":{\"ordinary\":\"fragment\",\"sandbox\":{\"enabled\":true}}}");
        assertEquals("base", source(base).get("yca.ordinary"));
        Files.createDirectories(directory.resolve("project/.yca"));
        write("project/.yca/configuration.json", "{}");
        assertNull(source(directory).get("yca.ordinary"));
        assertEquals("true", source(directory).get("yca.sandbox.enabled"));
        write("project/.yca/configuration.json", "{\"$inherit\":true}");
        assertEquals("fragment", source(directory).get("yca.ordinary"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesFusionFlatteningForFilesAndDirectories(final boolean directorySource) throws IOException {
        final var base = write("configuration.json", """
                {"yca":{"primitive-list":["one",null,2,true],"empty":[],
                  "objects":[null,{"entry-name":"kept"}],
                  "properties":{"$asList":true,"literal.key":"line\\nnext=\u00e9","ignored":null},
                  "map":{"$asList":true,"entry":{"name":"nested"}}}}
                """);
        final var source = source(directorySource ? directory : base);
        assertEquals("one, 2, true", source.get("yca.primitive-list"));
        assertEquals("0", source.get("empty.length"));
        assertEquals("2", source.get("objects.length"));
        assertNull(source.get("objects.0"));
        assertEquals("kept", source.get("objects.1.entry.name"));
        assertEquals("1", source.get("map.length"));
        assertEquals("entry", source.get("map.0.key"));
        assertEquals("nested", source.get("map.0.value.name"));
        final var properties = new Properties();
        properties.load(new StringReader(source.get("properties")));
        assertEquals(Map.of("literal.key", "line\nnext=\u00e9"), properties);
    }

    @Test
    void projectProviderMarkerIsComputedFromTheProjectOnly() throws IOException {
        final var base = write("configuration.json", """
                {"provider":{"model":"global"},"configuration.project.providerSettings":true}
                """);
        Files.createDirectories(directory.resolve("project/.yca"));
        write("project/.yca/configuration.json", """
                {"$inherit":true,"configuration-project-providerSettings":true}
                """);
        final var inherited = source(base);
        assertEquals("global", inherited.get("yca.provider.model"));
        assertEquals("false", inherited.get(LazyJsonConfigurationSource.PROJECT_PROVIDER_SETTINGS));

        write("project/.yca/configuration.json", """
                {"configuration.project.providerSettings":false,"yca":{"httpClient-timeout":10}}
                """);
        final var local = source(base);
        assertNull(local.get("yca.provider.model"));
        assertEquals("true", local.get(LazyJsonConfigurationSource.PROJECT_PROVIDER_SETTINGS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"!invalid", "[]", "null"})
    void rejectsInvalidFragmentsByPath(final String json) throws IOException {
        final var invalid = write("bad.sorted.yca.json", json);
        final var error = assertThrows(
                IllegalArgumentException.class, () -> source(directory).get("yca.winner"));
        assertTrue(error.getMessage().contains(invalid.toString()), error::getMessage);
    }

    private Path write(final String name, final String json) throws IOException {
        return Files.writeString(directory.resolve(name), json);
    }

    private LazyJsonConfigurationSource source(final Path global) {
        return new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(Map.of(
                "yca.configuration.json",
                global.toString(),
                "yca.workingDir",
                directory.resolve("project").toString())))));
    }
}
