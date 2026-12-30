/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpMcpForwardingTest {
    private static final String COMMAND = ScriptedAcpPeer.javaExecutable();
    private static final String URL = "https://example.invalid/mcp";
    private static final Map<String, ?> STDIO = Map.of(
            "name", "local", "command", COMMAND, "args", List.of("--stdio", "literal argument"), "enabled", true);
    private static final Map<String, ?> HTTP = Map.of("name", "remote", "url", URL, "enabled", true);
    private static final String SECRET = "do-not-disclose";

    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(strings = {"load", "resume"})
    void forwardsExactSelectionOnNewAndRestore(final String method, @Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = fixture(
                mapper,
                "mcp-" + method,
                List.of("remote", "local"),
                servers(HTTP, STDIO, Map.of("name", "other", "apiKey", SECRET, "enabled", true)))) {
            final var workspace = Files.createDirectory(root.resolve("workspace"));
            fixture.registry.acquire("first", "peer", workspace.resolve("..").resolve("workspace"));
            fixture.registry.restore("second", "peer", workspace, "restored-id");

            final var expected = List.of(
                    Map.of("type", "http", "name", "remote", "url", URL, "headers", List.of()),
                    Map.of("name", "local", "command", COMMAND, "args", STDIO.get("args"), "env", List.of()));
            assertEquals(
                    Map.of("cwd", workspace.toRealPath().toString(), "mcpServers", expected),
                    params(fixture, "session/new"));
            assertEquals(
                    Map.of(
                            "cwd",
                            workspace.toRealPath().toString(),
                            "mcpServers",
                            expected,
                            "sessionId",
                            "restored-id"),
                    params(fixture, "session/" + method));
            assertEquals(
                    fixture.launch.toRealPath().toString(),
                    fixture.frames().getFirst().get("cwd"));
            assertFalse(fixture.frames().toString().contains(SECRET));
        }
    }

    @Test
    void stdioWorksWithoutOptionalCapabilities(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = fixture(mapper, "normal", List.of("local"), servers(STDIO, HTTP))) {
            fixture.registry.acquire("first", "peer", root);
            assertEquals(
                    List.of(Map.of("name", "local", "command", COMMAND, "args", STDIO.get("args"), "env", List.of())),
                    params(fixture, "session/new").get("mcpServers"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"normal", "mcp-sse"})
    void neverSendsSessionSetupWithoutRequiredCapability(final String scenario, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = fixture(mapper, scenario, List.of("local", "remote"), servers(STDIO, HTTP))) {
            final var error = assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("a", "peer", root));
            assertTrue(error.getMessage().contains("mcpCapabilities.http"));
            assertEquals(1, fixture.frames("method", "initialize").size());
            assertTrue(fixture.frames("method", "session/new").isEmpty());
        }
    }

    @Test
    void wildcardForwardsCredentialsAndSkipsUnsupportedServers(@Fusion final JsonMapper mapper) throws Exception {
        final var remote = new HashMap<String, Object>(HTTP);
        remote.put("apiKey", SECRET);
        remote.put("headers", List.of("X-Test=value=with=equals"));
        final var local = new HashMap<String, Object>(STDIO);
        local.put("env", List.of("API_KEY=" + SECRET));
        try (final var fixture = fixture(
                mapper,
                "mcp-load",
                List.of("*"),
                servers(
                        remote,
                        local,
                        Map.of("name", "disabled", "enabled", false),
                        Map.of("name", "custom-dir", "enabled", true, "dir", ".")))) {
            assertEquals(
                    List.of(
                            new AcpProcessRegistry.McpTarget("remote", "http"),
                            new AcpProcessRegistry.McpTarget("local", "stdio")),
                    fixture.registry.mcpTargets("peer"));
            fixture.registry.acquire("first", "peer", root);
            assertEquals(
                    List.of(
                            Map.of(
                                    "type",
                                    "http",
                                    "name",
                                    "remote",
                                    "url",
                                    URL,
                                    "headers",
                                    List.of(
                                            Map.of("name", "Authorization", "value", "Bearer " + SECRET),
                                            Map.of("name", "X-Test", "value", "value=with=equals"))),
                            Map.of(
                                    "name",
                                    "local",
                                    "command",
                                    COMMAND,
                                    "args",
                                    STDIO.get("args"),
                                    "env",
                                    List.of(Map.of("name", "API_KEY", "value", SECRET)))),
                    params(fixture, "session/new").get("mcpServers"));
        }
    }

    @Test
    void neverSelectsServersWithoutOptIn(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = fixture(mapper, "mcp-load", List.of(), servers(STDIO, HTTP))) {
            fixture.registry.acquire("first", "peer", root);
            fixture.registry.restore("second", "peer", root, "restored-id");
            assertEquals(List.of(), params(fixture, "session/new").get("mcpServers"));
            assertEquals(List.of(), params(fixture, "session/load").get("mcpServers"));
        }
    }

    @ParameterizedTest
    @MethodSource("unsafeSelections")
    void rejectsUnsafeSelectionBeforeStartingPeer(
            final List<String> names, final Map<String, ?> mcp, final String reason, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = fixture(mapper, "mcp-load", names, mcp)) {
            final var error = assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("a", "peer", root));
            assertTrue(error.getMessage().contains(reason), error::getMessage);
            assertFalse(error.getMessage().contains(SECRET));
            assertEquals(AcpProcessRegistry.Status.NOT_STARTED, fixture.registry.status("peer"));
            assertTrue(fixture.frames().isEmpty());
        }
    }

    private static Stream<Arguments> unsafeSelections() {
        return Stream.of(
                Arguments.of(List.of("remote"), Map.of("enabled", false, "servers", List.of(HTTP)), "yca.mcp.enabled"),
                Arguments.of(
                        List.of("local"),
                        servers(Map.of("name", "local", "command", COMMAND, "enabled", false)),
                        "disabled"),
                Arguments.of(List.of("Remote"), servers(HTTP), "exactly one"),
                Arguments.of(List.of("remote"), servers(HTTP, HTTP), "exactly one"),
                Arguments.of(List.of("remote", "remote"), servers(HTTP), "unique"),
                Arguments.of(List.of("yca"), servers(), "built-in"),
                Arguments.of(
                        List.of("remote"),
                        Map.of(
                                "enabled",
                                true,
                                "oauthServers",
                                List.of(Map.of("name", "remote", "url", URL, "enabled", true))),
                        "OAuth"),
                Arguments.of(List.of("*", "remote"), servers(HTTP), "must be the only entry"),
                unsafeHttp("headers", List.of("Authorization" + SECRET), "expected KEY=VALUE"),
                unsafeHttp("url", "https://user:" + SECRET + "@example.invalid/mcp", "without user info"),
                unsafeHttp("url", URL + "?key=" + SECRET, "without user info"),
                unsafeHttp("url", URL + "#" + SECRET, "without user info"),
                unsafeHttp("url", "sse://example.invalid/mcp", "HTTP(S) URL"),
                unsafeHttp("command", COMMAND, "HTTP MCP must not"),
                Arguments.of(
                        List.of("local"),
                        servers(Map.of("name", "local", "command", "npx", "enabled", true)),
                        "absolute command"),
                Arguments.of(
                        List.of("local"),
                        servers(Map.of("name", "local", "command", COMMAND, "enabled", true, "dir", ".")),
                        "dir cannot be represented"),
                Arguments.of(
                        List.of("local"),
                        servers(Map.of(
                                "name",
                                "local",
                                "command",
                                COMMAND,
                                "enabled",
                                true,
                                "env",
                                List.of("API_KEY" + SECRET))),
                        "invalid MCP env entry"));
    }

    private static Arguments unsafeHttp(final String key, final Object value, final String reason) {
        final var definition = new HashMap<String, Object>(HTTP);
        definition.put(key, value);
        return Arguments.of(List.of("remote"), servers(definition), reason);
    }

    private static Map<String, ?> servers(final Map<?, ?>... definitions) {
        return Map.of("enabled", true, "servers", List.of(definitions));
    }

    private AcpTransportFixture fixture(
            final JsonMapper mapper, final String scenario, final List<String> names, final Map<String, ?> mcp)
            throws Exception {
        return new AcpTransportFixture(
                mapper, root, scenario, new AcpProcessRegistry.Deadlines(5_000, 500, 60_000), null, names, mcp);
    }

    private static Map<String, Object> params(final AcpTransportFixture fixture, final String method) {
        return AcpWire.object(fixture.frames("method", method).getFirst().get("params"));
    }
}
