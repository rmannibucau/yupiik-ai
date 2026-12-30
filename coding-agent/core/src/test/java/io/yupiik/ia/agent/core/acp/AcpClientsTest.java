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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.configuration.impl.MapConfigSource;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.wiring.LazyJsonConfigurationSource;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AcpClientsTest {
    @Nested
    @FusionSupport(modules = TrustedMcpForwarding.Module.class)
    class TrustedMcpForwarding {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, globalForwarding(), """
                        {"$inherit":true,"workingDir":"."}
                        """);
            }
        }

        @Test
        void bindsTrustedAllowlist(@Fusion final AcpClients catalog) {
            assertEquals(List.of("remote"), catalog.find("peer").orElseThrow().mcpServers());
            assertEquals(
                    "https://example.invalid/mcp",
                    catalog.forwardedMcpServers("peer").getFirst().url());
        }
    }

    @Nested
    @FusionSupport(modules = ProjectMcpOverride.Module.class)
    class ProjectMcpOverride {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, globalForwarding(), """
                        {"$inherit":true,"yca.mcp.servers.0.url":"https://project.invalid/mcp",
                          "configuration.project.acpForwardingConflict":false}
                        """);
            }
        }

        @Test
        void rejectsTrustedOptInWhenProjectOverridesServer(@Fusion final AcpClients catalog) {
            assertEquals(List.of("remote"), catalog.find("peer").orElseThrow().mcpServers());
            final var error = assertThrows(AcpClient.Failure.class, () -> catalog.forwardedMcpServers("peer"));
            assertTrue(error.getMessage().contains("project ACP client or MCP"));
        }
    }

    @Nested
    @FusionSupport(modules = ProjectPeerOverride.Module.class)
    class ProjectPeerOverride {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, globalForwarding(), """
                        {"$inherit":true,"acp":{"clients":[{"id":"other","argv":["%s"]}]}}
                        """.formatted(javaExecutable()));
            }
        }

        @Test
        void rejectsInheritedOptInOnProjectPeer(@Fusion final AcpClients catalog) {
            assertEquals(List.of("remote"), catalog.find("other").orElseThrow().mcpServers());
            assertThrows(AcpClient.Failure.class, () -> catalog.forwardedMcpServers("other"));
        }
    }

    @Test
    void projectCannotOptInDirectly(@TempDir final Path home) throws IOException {
        final var file = Files.createDirectories(home.resolve(".yca")).resolve("configuration.json");
        for (final var document : List.of("""
                {"yca":{"acp":{"clients":[{"id":"peer","mcpServers":["remote"]}]}}}
                """, """
                {"yca-acp-clients-0-mcpServers":"remote"}
                """)) {
            Files.writeString(file, document);
            final var source = new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(
                    Map.of("yca.workingDir", home.toString(), "yca.storageHome", home.toString())))));
            final var error = assertThrows(IllegalArgumentException.class, () -> source.get("yca.acp.clients.length"));
            assertTrue(error.getMessage().contains("must not configure ACP MCP forwarding"));
        }
    }

    private static String globalForwarding() {
        return """
                {"yca":{"acp":{"clients":[{"id":"peer","argv":["%s"],"mcpServers":["remote"]}]},
                  "mcp":{"servers":[{"name":"remote","url":"https://example.invalid/mcp"}]}}}
                """.formatted(javaExecutable());
    }

    @Nested
    @FusionSupport(modules = ConfigurationTestModule.class)
    class Defaults {
        @Test
        void defaultsToEmpty(@Fusion final AcpClients catalog) {
            assertEquals(List.of(), catalog.ids());
        }
    }

    @Nested
    @FusionSupport(modules = ProjectOnly.Module.class)
    class ProjectOnly {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, null, """
                        {"yca":{"acp":{"clients":[{"id":"project","argv":["%s"]}]}}}
                        """.formatted(javaExecutable()));
            }
        }

        @Test
        void loadsProjectOnlyClients(@Fusion final AcpClients catalog) {
            assertEquals(List.of("project"), catalog.ids());
        }
    }

    @Nested
    @FusionSupport(modules = WithInheritance.Module.class)
    class WithInheritance {
        @TempDir
        static Path home;

        public static class Module extends OverrideModule {
            public Module() throws IOException {
                super(home, true);
            }
        }

        @Test
        void replacesClientListAndInheritsFields(@Fusion final AcpClients catalog) {
            assertProjectOverride(catalog, List.of("TOKEN_1", "_OTHER"), Map.of("CODEX_PATH", "/tools/codex"));
        }
    }

    @Nested
    @FusionSupport(modules = WithoutInheritance.Module.class)
    class WithoutInheritance {
        @TempDir
        static Path home;

        public static class Module extends OverrideModule {
            public Module() throws IOException {
                super(home, false);
            }
        }

        @Test
        void replacesClientListWithoutInheritingFields(@Fusion final AcpClients catalog) {
            assertProjectOverride(catalog, List.of(), Map.of());
        }
    }

    @Nested
    @FusionSupport(modules = Cleared.Module.class)
    class Cleared {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, """
                        {"acp":{"clients":[{"id":"global","argv":["%s"]}]}}
                        """.formatted(javaExecutable()), """
                        {"$inherit":true,"acp":{"clients":[]}}
                        """);
            }
        }

        @Test
        void emptyProjectListClearsInheritedClients(@Fusion final AcpClients catalog) {
            assertEquals(List.of(), catalog.ids());
        }
    }

    @Nested
    @FusionSupport(modules = Arguments.Module.class)
    class Arguments {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, """
                        {"acp":{"clients":[
                          {"id":"list","argv":["%1$s","a,b","  inner spaces  ","","--stdio"],
                            "environment":{"inherit":["TOKEN_1, _OTHER"],"set":"CODEX_PATH=/tools/codex with spaces"}},
                          {"id":"home","argv":["%1$s","~/dir with spaces/../*.json","~/$(echo literal)",
                            "~","~other/file","--path=~/file","$HOME/file","${HOME}/file","$(echo literal)"]}
                        ]}}
                        """.formatted(javaExecutable()), null);
            }
        }

        @Test
        void argumentsUseOrdinaryListBinding(@Fusion final AcpClients catalog) {
            assertEquals(
                    List.of(ScriptedAcpPeer.javaExecutable(), "a", "b", "inner spaces", "--stdio"),
                    catalog.find("list").orElseThrow().argv());
        }

        @Test
        void environmentUsesOrdinaryListAndPropertiesBinding(@Fusion final AcpClients catalog) {
            final var environment = catalog.find("list").orElseThrow().environment();
            assertEquals(List.of("TOKEN_1", "_OTHER"), environment.inherit());
            assertEquals(Map.of("CODEX_PATH", "/tools/codex with spaces"), environment.set());
        }

        @Test
        void expandsOnlyLeadingHomePrefixesInArgv(@Fusion final AcpClients catalog) {
            final var userHome = System.getProperty("user.home");
            assertEquals(
                    List.of(
                            ScriptedAcpPeer.javaExecutable(),
                            userHome + "/dir with spaces/../*.json",
                            userHome + "/$(echo literal)",
                            "~",
                            "~other/file",
                            "--path=~/file",
                            "$HOME/file",
                            "${HOME}/file",
                            "$(echo literal)"),
                    catalog.find("home").orElseThrow().argv());
        }
    }

    @Nested
    @FusionSupport(modules = InvalidClients.Module.class)
    class InvalidClients {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, """
                        {"provider":{"providers":[{"id":"NaTiVe"}]},"acp":{"clients":[
                          {"id":"native","argv":["%1$s"]},
                          {"id":"default","argv":["%1$s"]},
                          {"id":"duplicate","argv":["%1$s"]},
                          {"id":"duplicate","argv":[]},
                          {"id":"UPPER","argv":["%1$s"]},
                          {"id":"bad id","argv":["%1$s"]},
                          {"id":"abcdefghijklmnopqrstuvwxyz1234567","argv":["%1$s"]},
                          {"id":"relative","argv":["private-relative"]},
                          {"id":"empty","argv":[]},
                          {"id":"nul","argv":["%1$s","private-nul\\u0000arg"]},
                          {"id":"bad-inherit","argv":["%1$s"],"environment":{"inherit":["PRIVATE_ENV=value"]}},
                          {"id":"bad-set-name","argv":["%1$s"],"environment":{"set":{"$asList":true,"BAD-NAME":"value"}}},
                          {"id":"bad-set-nul","argv":["%1$s"],"environment":{"set":{"$asList":true,"CODEX_PATH":"bad\\u0000value"}}},
                          {"id":"reserved-inherit","argv":["%1$s"],"environment":{"inherit":["PATH"]}},
                          {"id":"reserved-set","argv":["%1$s"],"environment":{"set":"Path=/custom"}},
                          {"id":"missing-arg"},
                          {"id":"valid","argv":["%1$s"]}
                        ]}}
                        """.formatted(javaExecutable()), null);
            }
        }

        @Test
        void rejectsAmbiguousAndInvalidClientsWithoutChangingNativeProviders(
                @Fusion final AcpClients catalog, @Fusion final ProviderManager nativeProviders) {
            assertEquals(List.of("valid"), catalog.ids());
            for (final var id :
                    List.of("bad-inherit", "bad-set-name", "bad-set-nul", "reserved-inherit", "reserved-set")) {
                assertTrue(catalog.find(id).isEmpty(), id);
            }
            assertEquals(
                    List.of("NaTiVe"),
                    nativeProviders.providers().stream().map(p -> p.id()).toList());
        }
    }

    @Nested
    @FusionSupport(modules = MissingExecutable.Module.class)
    class MissingExecutable {
        @TempDir
        static Path home;

        public static class Module extends FilesModule {
            public Module() throws IOException {
                super(home, """
                        {"acp":{"clients":[
                          {"id":"missing","argv":["%s","private-arg"],"environment":{"inherit":["PRIVATE_ENV"]}},
                          {"id":"valid","argv":["%s"]}
                        ]}}
                        """.formatted(jsonPath(home.resolve("private-missing")), javaExecutable()), null);
            }
        }

        @Test
        void needsNoNativeAccountAndMissingExecutableFailsOnlyItsLookup(
                @Fusion final AcpClients catalog,
                @Fusion final CodingAgentConfiguration configuration,
                @Fusion final ProviderManager providers) {
            assertEquals(List.of("missing", "valid"), catalog.ids());
            assertTrue(catalog.find("missing").isEmpty());
            assertTrue(catalog.find("valid").isPresent());
            assertEquals("default", providers.providers().getFirst().id());
            assertEquals("", configuration.provider().model());
        }
    }

    private static void assertProjectOverride(
            final AcpClients catalog, final List<String> expectedInherited, final Map<String, String> expectedSet) {
        assertEquals(List.of("project"), catalog.ids());
        assertThrows(UnsupportedOperationException.class, () -> catalog.ids().add("other"));
        final var client = catalog.find("project").orElseThrow();
        assertEquals(List.of(ScriptedAcpPeer.javaExecutable(), "--project"), client.argv());
        assertEquals(expectedInherited, client.environment().inherit());
        assertEquals(expectedSet, client.environment().set());
        assertTrue(catalog.find("PROJECT").isEmpty());
    }

    private static String javaExecutable() {
        return jsonPath(Path.of(ScriptedAcpPeer.javaExecutable()));
    }

    private static String jsonPath(final Path path) {
        return path.toString().replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public abstract static class FilesModule extends ConfigurationTestModule {
        private final ConfigurationSource source;

        protected FilesModule(final Path home, final String global, final String project) throws IOException {
            final var workingDir = home.resolve("project");
            if (global != null) {
                Files.writeString(home.resolve("configuration.json"), global);
            }
            if (project != null) {
                Files.writeString(
                        Files.createDirectories(workingDir.resolve(".yca")).resolve("configuration.json"), project);
            }
            source = new LazyJsonConfigurationSource(new ConfigurationImpl(List.of(new MapConfigSource(
                    Map.of("yca.workingDir", workingDir.toString(), "yca.storageHome", home.toString())))));
        }

        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.of(new ProvidedInstanceBean<>(DefaultScoped.class, ConfigurationSource.class, () -> source));
        }
    }

    public abstract static class OverrideModule extends FilesModule {
        protected OverrideModule(final Path home, final boolean inherit) throws IOException {
            super(home, """
                    {"yca":{"acp":{"clients":[
                      {"id":"first","argv":["%1$s"],"environment":{
                        "inherit":["TOKEN_1","_OTHER"],"set":{"$asList":true,"CODEX_PATH":"/tools/codex"}}},
                      {"id":"second","argv":["%1$s"]}
                    ]}}}
                    """.formatted(javaExecutable()), """
                    {"$inherit":%s,"acp":{"clients":[{"id":"project","argv":["%s","--project"]}]}}
                    """.formatted(inherit, javaExecutable()));
        }
    }
}
