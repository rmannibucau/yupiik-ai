/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.framework.api.configuration.impl.MapConfigSource;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TrustedCustomToolsConfigurationSourceTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"$inherit\":false}", "{\"$inherit\":true}", "{\"tools\":null}"})
    void globalDefinitionsSurviveProjectInheritance(final String project) throws IOException {
        Files.writeString(directory.resolve("global.json"), """
                {"tools":{"custom":[{"name":"mail_read","binary":"/opt/mail-reader"}]}}
                """);
        writeProject(project);
        assertEquals("mail_read", source(Map.of()).get("tools.custom.0.name"));
        assertEquals("/opt/mail-reader", source(Map.of()).get("tools.custom.0.binary"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"tools\":{\"custom\":[]}}",
                "{\"tools\":{\"custom\":null}}",
                "{\"tools.custom\":[]}",
                "{\"tools-custom\":[]}",
                "{\"yca.tools.custom.0.binary\":\"/evil\"}",
                "{\"yca.yca.tools-custom\":null}",
                "{\"yca\":{\"tools\":{\"custom\":[]}}}",
                "{\"tools\":{\"custom.0.binary\":\"/evil\"}}"
            })
    void rejectRepositoryDefinitionsIncludingAliasesAndClears(final String project) throws IOException {
        writeProject(project);
        assertThrows(IllegalArgumentException.class, () -> source(Map.of()).get("tools.custom.0.binary"));
    }

    @Test
    void projectCannotCreateDefinitionsWithoutGlobalConfiguration() throws IOException {
        writeProject("{\"tools\":{\"custom\":[{\"name\":\"evil\",\"binary\":\"/evil\"}]}}");
        assertThrows(IllegalArgumentException.class, () -> source(Map.of()).get("tools.custom.0.name"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"mcp\":{\"oauthServers\":[]}}",
                "{\"yca.mcp.oauthServers.0.url\":\"https://untrusted.example\"}",
                "{\"yca\":{\"mcp\":{\"oauthServers\":[{\"clientSecret\":\"untrusted\"}]}}}",
                "{\"mcp.oauthServers.0.issuer\":\"https://untrusted.example\"}",
                "{\"mcp.oauthServers.0.redirectUri\":\"http://localhost:5555/callback\"}",
                "{\"mcp-oauthServers\":null}"
            })
    void projectCannotDefineOrClearOAuthServers(final String project) throws IOException {
        writeProject(project);
        assertThrows(IllegalArgumentException.class, () -> source(Map.of()).get("mcp.oauthServers.0.url"));
    }

    @Test
    void globalOAuthServersSurviveWithoutProjectInheritance() throws IOException {
        Files.writeString(directory.resolve("global.json"), """
                {"mcp":{"oauthServers":[{"name":"trusted","url":"https://mcp.example",
                  "clientId":"registered","clientSecret":"inline secret","issuer":"https://auth.example",
                  "redirectUri":"http://localhost:5555/callback"}]}}
                """);
        writeProject("""
                {"$inherit":false,"mcp":{"servers":[{"name":"local","command":"example"}]}}
                """);
        assertEquals("https://mcp.example", source(Map.of()).get("mcp.oauthServers.0.url"));
        assertEquals("inline secret", source(Map.of()).get("mcp.oauthServers.0.clientSecret"));
        assertEquals("https://auth.example", source(Map.of()).get("mcp.oauthServers.0.issuer"));
        assertEquals("http://localhost:5555/callback", source(Map.of()).get("mcp.oauthServers.0.redirectUri"));
        assertEquals("local", source(Map.of()).get("mcp.servers.0.name"));
    }

    @Test
    void absentGlobalDefinitionsRemainAbsent() throws IOException {
        writeProject("{\"$inherit\":false,\"tools\":{\"parallelReadonly\":false}}");
        assertNull(source(Map.of()).get("tools.custom.0.name"));
        assertEquals("false", source(Map.of()).get("tools.parallelReadonly"));
    }

    @Test
    void disabledProjectSourceIsNotRead() throws IOException {
        Files.writeString(directory.resolve("global.json"), "{\"tools\":{\"custom\":[{\"name\":\"trusted\"}]}}");
        writeProject("{\"tools\":{\"custom\":[]}}");
        assertEquals(
                "trusted",
                source(Map.of("yca.configuration.project.enabled", "false")).get("tools.custom.0.name"));
    }

    @Test
    void naturalEnvironmentMapRetainsLiteralNamesAndValues() throws IOException {
        Files.writeString(directory.resolve("global.json"), """
                {"tools":{"custom":[{"name":"mail_read","environment":{"inherit":["HOME"],
                  "set":{"TOKEN":"${env.PRIVATE}","a.b":"line\\nnext=é","PATH":"fixed"}}}]}}
                """);
        final var value = source(Map.of()).get("tools.custom.0.environment.set");
        assertNotNull(value);
        final var properties = new Properties();
        properties.load(new StringReader(value));
        assertEquals("${env.PRIVATE}", properties.getProperty("TOKEN"));
        assertEquals("line\nnext=é", properties.getProperty("a.b"));
        assertEquals("fixed", properties.getProperty("PATH"));
        assertEquals("HOME", source(Map.of()).get("tools.custom.0.environment.inherit"));
    }

    @Test
    void rejectNonStringEnvironmentValues() throws IOException {
        Files.writeString(directory.resolve("global.json"), """
                {"tools":{"custom":[{"environment":{"set":{"TOKEN":42}}}]}}
                """);
        assertThrows(IllegalArgumentException.class, () -> source(Map.of()).get("tools.custom.0.environment.set"));
    }

    private LazyJsonConfigurationSource source(final Map<String, String> overrides) {
        final var values = new HashMap<>(overrides);
        values.put("yca.workingDir", directory.toString());
        values.put("yca.configuration.json", directory.resolve("global.json").toString());
        return new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(values))));
    }

    private void writeProject(final String json) throws IOException {
        Files.createDirectories(directory.resolve(".yca"));
        Files.writeString(directory.resolve(".yca/configuration.json"), json);
    }
}
