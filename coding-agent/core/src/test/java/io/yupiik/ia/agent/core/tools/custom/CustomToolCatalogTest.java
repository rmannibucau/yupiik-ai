/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.ToolsConfiguration;
import io.yupiik.ia.agent.core.mcp.McpManager;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class CustomToolCatalogTest {
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}";

    @Test
    void snapshotsSortsAndSkipsDisabledEntries(final JsonMapper mapper) {
        final var executor = executor();
        final var disabled =
                new CustomToolConfiguration(null, null, "not JSON", null, null, null, null, false, false, 0, 0, 0);
        final var catalog = catalog(mapper, executor, config("zebra", SCHEMA), disabled, config("alpha", SCHEMA));
        assertEquals(
                List.of("alpha", "zebra"),
                catalog.tools().stream().map(EmbeddedTool::name).toList());
        assertSame(catalog.tools().getFirst(), catalog.find("alpha"));
        assertNull(catalog.find("missing"));
        assertNull(catalog.find(null));
        assertThrows(UnsupportedOperationException.class, () -> catalog.tools().clear());
        assertThrows(
                IllegalArgumentException.class,
                () -> catalog(mapper, executor, config("same", SCHEMA), config("same", SCHEMA)));
    }

    @Test
    void rejectsNonObjectSchemasWithoutEchoingInput(final JsonMapper mapper) {
        for (final var schema : List.of("[]", "true", "null", "{}", "{\"type\":\"string\"}", "private-secret")) {
            final var failure = assertThrows(
                    IllegalArgumentException.class, () -> catalog(mapper, executor(), config("tool", schema)));
            assertFalse(failure.getMessage().contains("private-secret"));
            assertNull(failure.getCause());
        }
    }

    @Test
    void rejectsIncompleteOrPermissiveSchemaDocumentsWithoutParserDetails(final JsonMapper mapper) {
        for (final var schema : List.of(
                SCHEMA + " private-secret",
                SCHEMA + " {}",
                SCHEMA + "\u000b",
                "{\"type\":\"object\",\"private-secret\":01}",
                "{\"type\":\"object\",\"private-secret\":1.}",
                "{\"type\":\"object\",\"private-secret\":1e+}",
                "{\"type\":\"object\",\"private-secret\":+1}",
                "{\"type\":\"object\",\"private-secret\":[1,]}",
                "{\"type\":\"object\",\"private-secret\":\"\\x20\"}")) {
            final var failure = assertThrows(
                    IllegalArgumentException.class, () -> catalog(mapper, executor(), config("tool", schema)));
            assertEquals("Custom tool jsonSchema must be a JSON object schema", failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
        }
    }

    @Test
    void descriptorContainsOnlySafeImmutableMetadataAndCanonicalRevision(final JsonMapper mapper) {
        final var first = catalog(mapper, executor(), config("query", SCHEMA)).find("query");
        final var reordered = "{\"properties\":{\"query\":{\"type\":\"string\"}},\"type\":\"object\"}";
        final var privateConfig = new CustomToolConfiguration(
                "query",
                "Search",
                reordered,
                "/private/executable",
                List.of("secret-argument"),
                "/private/directory",
                new SandboxEnvironmentConfiguration(List.of("PRIVATE_AMBIENT"), Map.of("TOKEN", "private-value")),
                true,
                false,
                120,
                512,
                2048);
        final var second = catalog(mapper, executor(), privateConfig).find("query");
        assertEquals(first.descriptor().revision(), second.descriptor().revision());
        assertTrue(first.descriptor().revision().matches("[0-9a-f]{64}"));
        final var changed = catalog(mapper, executor(), config("query", "{\"type\":\"object\"}"))
                .find("query");
        assertNotEquals(first.descriptor().revision(), changed.descriptor().revision());
        final var readonlyConfig = new CustomToolConfiguration(
                "query", "Search", SCHEMA, "/bin/query", List.of(), null, null, true, true, 60, 1024, 1024);
        final var readonly = catalog(mapper, executor(), readonlyConfig).find("query");
        assertTrue(readonly.readonly());
        assertNotEquals(first.descriptor().revision(), readonly.descriptor().revision());
        assertThrows(
                IllegalArgumentException.class,
                () -> new CustomExecutableTool(readonlyConfig, first.descriptor(), executor()));
        final var wire = mapper.toString(second.descriptor());
        final var fields = mapper.fromString(Map.class, wire);
        assertEquals(Set.of("name", "description", "schema", "readonly", "revision"), fields.keySet());
        for (final var privateValue :
                List.of("/private/", "secret-argument", "PRIVATE_AMBIENT", "TOKEN", "private-value")) {
            assertFalse(wire.contains(privateValue));
        }
        assertThrows(UnsupportedOperationException.class, () -> first.schema().put("extra", true));
        assertThrows(
                UnsupportedOperationException.class,
                () -> ((Map<?, ?>) first.schema().get("properties")).clear());
        final var withArray = catalog(mapper, executor(), config("array", "{\"type\":\"object\",\"enum\":[null,{}]}"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> ((List<?>) withArray.find("array").schema().get("enum")).clear());
    }

    @Test
    void adapterDelegatesWithoutChangingArgumentsOrContext(final JsonMapper mapper) {
        final var config = config("delegate", SCHEMA);
        final var args = Map.<String, Object>of("query", "literal ${value}");
        final var result = ToolResult.ok("delegated");
        final var executor = new CustomToolExecutor() {
            @Override
            public ToolResult execute(
                    final CustomToolConfiguration actual,
                    final Map<String, Object> actualArgs,
                    final ToolContext actualContext) {
                assertEquals(config, actual);
                assertSame(args, actualArgs);
                assertNull(actualContext);
                return result;
            }
        };
        final var tool = catalog(mapper, executor, config).find("delegate");
        assertEquals("Search", tool.description(Path.of("/")));
        assertEquals(ToolCategory.CUSTOM, tool.category());
        assertEquals("custom:delegate", tool.sandboxIntegrationId());
        assertFalse(tool.readonly());
        assertSame(result, tool.execute(args, null));
    }

    @Test
    void registryMergesWithoutShadowingBuiltinsOrMcpAndRechecksDynamicCollisions(final JsonMapper mapper) {
        final var custom = catalog(mapper, executor(), config("custom_query", SCHEMA));
        final var originals = new ArrayList<EmbeddedTool>();
        final var registry = new ToolRegistry(
                new McpManager() {
                    @Override
                    public List<EmbeddedTool> tools() {
                        return List.copyOf(originals);
                    }
                },
                custom);
        originals.add(stub("read_file", ToolCategory.READ));
        originals.add(stub("mcp_search", ToolCategory.MCP));
        assertEquals(
                List.of("custom_query", "mcp_search", "read_file"),
                registry.tools().stream().map(EmbeddedTool::name).toList());
        assertSame(custom.find("custom_query"), registry.tool("custom_query"));
        assertTrue(registry.toWireTools(Path.of("/")).stream()
                .anyMatch(tool -> "custom_query".equals(tool.function().name())));
        for (final var category : List.of(ToolCategory.READ, ToolCategory.MCP)) {
            originals.add(stub("custom_query", category));
            assertThrows(IllegalArgumentException.class, registry::tools);
            originals.removeLast();
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.withTools(List.of(stub("custom_query", ToolCategory.READ))));
    }

    @Test
    void oldToolsConfigurationConstructorKeepsEmptyCustomCatalog() {
        final var tools = new ToolsConfiguration(null, null, null, null, true, 1024, 3, false, null, null);
        assertEquals(List.of(), tools.custom());
        assertThrows(UnsupportedOperationException.class, () -> tools.custom().add(config("extra", SCHEMA)));
    }

    private static CustomToolCatalog catalog(
            final JsonMapper mapper, final CustomToolExecutor executor, final CustomToolConfiguration... configs) {
        final var configuration = mapper.fromString(
                CodingAgentConfiguration.class, "{\"tools\":{\"custom\":" + mapper.toString(List.of(configs)) + "}}");
        return new CustomToolCatalog(configuration, mapper, executor);
    }

    private static CustomToolConfiguration config(final String name, final String schema) {
        return new CustomToolConfiguration(
                name, "Search", schema, "/usr/bin/query", List.of(), null, null, true, false, 60, 1048576, 1048576);
    }

    private static CustomToolExecutor executor() {
        return new CustomToolExecutor() {
            @Override
            public ToolResult execute(
                    final CustomToolConfiguration config, final Map<String, Object> args, final ToolContext context) {
                throw new AssertionError("Catalog construction must not execute a process");
            }
        };
    }

    private static EmbeddedTool stub(final String name, final ToolCategory category) {
        return new EmbeddedTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description(final Path workdir) {
                return "Existing tool";
            }

            @Override
            public ToolCategory category() {
                return category;
            }

            @Override
            public Map<String, Object> schema() {
                return Map.of("type", "object");
            }

            @Override
            public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
                return ToolResult.ok("existing");
            }
        };
    }
}
