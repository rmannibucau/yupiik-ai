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

import static io.yupiik.ia.agent.core.acp.AcpTransportFixture.await;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.JsonMapperImpl;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpControlsTest {
    @TempDir
    Path root;

    @Test
    void configSnapshotsGroupedChoicesBooleanAndIdleNotifications(@Fusion final JsonMapper json) throws Exception {
        try (final var registry = registry(json, "new")) {
            final var a = registry.acquire("a", "peer", root);
            final var b = registry.acquire("b", "peer", root);
            final var initial = a.controls();
            assertEquals(List.of("models", "effort", "switch", "policy"), ids(initial));
            assertEquals(
                    List.of("model", "thought_level", "_custom", "mode"),
                    initial.options().stream().map(AcpControls.Option::category).toList());
            assertEquals(
                    List.of(new AcpControls.Choice("base", "Base"), new AcpControls.Choice("other", "Other")),
                    initial.options().getFirst().choices());
            final var notifications = new LinkedBlockingQueue<List<String>>();
            a.onControls(() -> notifications.add(ids(a.controls())));

            assertThrows(AcpClient.Failure.class, () -> a.setOption("models", "not-advertised"));
            a.setOption("models", "other");
            assertEquals(List.of("models", "switch", "mode"), notifications.poll(5, SECONDS));
            assertEquals("base", value(a, "models")); // Acknowledged, but the peer kept its own selection.
            a.setOption("switch", "true");
            assertEquals(List.of("models", "switch", "mode"), notifications.poll(5, SECONDS));
            assertEquals("true", value(a, "switch"));
            assertEquals("false", value(b, "switch"));

            b.prompt("idle-update", new AcpClient.Listener() {})
                    .toCompletableFuture()
                    .get(5, SECONDS);
            assertEquals(List.of("mode"), notifications.poll(5, SECONDS)); // Empty config replaces the entire list.
            assertEquals("ask", value(a, "mode"));
            assertEquals("base", initial.options().getFirst().value()); // Prior snapshot is immutable.
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"load", "resume"})
    void restoreInitialOptionsAndLegacyModeAcknowledgements(final String method, @Fusion final JsonMapper json) {
        try (final var registry = registry(json, method)) {
            final var restored = registry.restore("a", "peer", root, "saved");
            assertEquals(List.of("models", "mode"), ids(restored.controls()));
            assertEquals("other", value(restored, "models"));
            assertEquals("ask", value(restored, "mode"));
            restored.setOption("mode", "code"); // Peer sends an authoritative update before acknowledging.
            assertEquals("ask", value(restored, "mode"));
            restored.setOption("mode", "plan"); // No update; the legacy acknowledgement is sufficient.
            assertEquals("plan", value(restored, "mode"));
            if ("resume".equals(method)) {
                registry.release("a");
                registry.acquire("b", "peer", root); // Synchronize through the same still-open wire.
                assertFalse(Files.exists(root.resolve("closed-session")));
            }
        }
    }

    @Test
    void optionAndCloseErrorsStaySessionLocalAndDoNotLeakPeerText(@Fusion final JsonMapper json) throws Exception {
        try (final var registry = registry(json, "new")) {
            final var a = registry.acquire("a", "peer", root);
            final var b = registry.acquire("b", "peer", root);
            final var error = assertThrows(AcpClient.RpcFailure.class, () -> a.setOption("policy", "code"));
            assertEquals(1001, error.code());
            assertEquals("ACP peer rejected the request (JSON-RPC 1001)", error.getMessage());
            assertEquals("ask", value(a, "policy"));
            a.setOption("policy", "plan"); // A rejected set does not wedge the option pipeline.

            final var pending = CompletableFuture.runAsync(() -> a.setOption("policy", "ask"));
            await(() -> Files.exists(root.resolve("option-pending")));
            registry.release("a", "peer");
            assertInstanceOf(
                    AcpClient.Failure.class,
                    assertThrows(ExecutionException.class, () -> pending.get(2, SECONDS))
                            .getCause());
            assertFalse(a.isActive());
            assertTrue(a.controls().options().isEmpty());
            // The close error is returned before the next prompt result, proving it did not drop the
            // wire.
            b.prompt("check-close", new AcpClient.Listener() {})
                    .toCompletableFuture()
                    .get(5, SECONDS);
            assertEquals("s1", Files.readString(root.resolve("closed-session")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1001", "-32000"})
    void onlyStandardAuthErrorGetsSignInGuidance(final String scenario, @Fusion final JsonMapper json) {
        try (final var registry = registry(json, scenario)) {
            final var error = assertThrows(AcpClient.RpcFailure.class, () -> registry.acquire("a", "peer", root));
            assertEquals(Integer.parseInt(scenario), error.code());
            assertEquals("-32000".equals(scenario), error.getMessage().contains("Sign in"));
            assertFalse(error.getMessage().contains("private"));
        }
    }

    private static String value(final AcpClient.Binding binding, final String id) {
        return binding.controls().options().stream()
                .filter(option -> id.equals(option.id()))
                .findFirst()
                .orElseThrow()
                .value();
    }

    private static List<String> ids(final AcpControls controls) {
        return controls.options().stream().map(AcpControls.Option::id).toList();
    }

    private AcpProcessRegistry registry(final JsonMapper json, final String scenario) {
        final var args = List.of(
                ScriptedAcpPeer.javaExecutable(),
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                OptionsPeer.class.getName(),
                scenario,
                root.toString());
        final var configuration = json.fromString(
                CodingAgentConfiguration.class,
                json.toString(
                        Map.of("acp", Map.of("clients", List.of(new AcpClientConfiguration("peer", args, null))))));
        return new AcpProcessRegistry(
                new AcpClients(configuration), json, root, new AcpProcessRegistry.Deadlines(5_000, 500, 60_000));
    }

    public static final class OptionsPeer {
        private static final Map<String, Object> MODES = Map.of(
                "currentModeId",
                "ask",
                "availableModes",
                List.of(
                        Map.of("id", "ask", "name", "Ask"),
                        Map.of("id", "code", "name", "Code"),
                        Map.of("id", "plan", "name", "Plan")));

        public static void main(final String... args) throws Exception {
            final var scenario = args[0];
            final var root = Path.of(args[1]);
            try (final var json = new JsonMapperImpl(List.of(), ignored -> Optional.empty());
                    final var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                int sessions = 0;
                String line;
                while ((line = in.readLine()) != null) {
                    final var request = AcpWire.object(json.fromString(Object.class, line));
                    final var id = request.get("id");
                    final var params = AcpWire.object(request.get("params"));
                    final var session = params.get("sessionId");
                    switch ((String) request.get("method")) {
                        case "initialize" -> {
                            require(Map.of(
                                            "session",
                                            Map.of(
                                                    "configOptions",
                                                    Map.of("boolean", Map.of()),
                                                    "notices",
                                                    Map.of(),
                                                    "tokenUsage",
                                                    Map.of(),
                                                    "compaction",
                                                    Map.of()),
                                            "subagents",
                                            Map.of())
                                    .equals(params.get("clientCapabilities")));
                            final var caps = "resume".equals(scenario)
                                    ? Map.of("resume", Map.of(), "options", Map.of())
                                    : Map.of("close", Map.of(), "options", Map.of());
                            reply(
                                    json,
                                    id,
                                    Map.of(
                                            "protocolVersion",
                                            1,
                                            "agentCapabilities",
                                            Map.of("loadSession", true, "sessionCapabilities", caps)));
                        }
                        case "session/new" -> {
                            if ("1001".equals(scenario) || "-32000".equals(scenario)) {
                                error(json, id, Integer.parseInt(scenario));
                            } else {
                                reply(
                                        json,
                                        id,
                                        Map.of(
                                                "sessionId",
                                                "s" + ++sessions,
                                                "configOptions",
                                                options(false, true),
                                                "modes",
                                                MODES));
                            }
                        }
                        case "session/load", "session/resume" -> {
                            require(("session/" + scenario).equals(request.get("method")));
                            if ("load".equals(scenario)) {
                                configUpdate(json, session, List.of(model("other")));
                                reply(json, id, Map.of("modes", MODES));
                            } else {
                                reply(json, id, Map.of("modes", MODES, "configOptions", List.of(model("other"))));
                            }
                        }
                        case "session/set_config_option" -> {
                            require("s1".equals(session));
                            switch ((String) params.get("configId")) {
                                case "models" -> {
                                    require(params.get("type") == null && "other".equals(params.get("value")));
                                    reply(json, id, Map.of("configOptions", options(false, false)));
                                }
                                case "switch" -> {
                                    require("boolean".equals(params.get("type"))
                                            && Boolean.TRUE.equals(params.get("value")));
                                    reply(json, id, Map.of("configOptions", options(true, false)));
                                }
                                case "policy" -> {
                                    switch ((String) params.get("value")) {
                                        case "code" -> error(json, id, 1001);
                                        case "plan" -> reply(json, id, Map.of("configOptions", options(false, true)));
                                        case "ask" -> Files.createFile(root.resolve("option-pending"));
                                        default -> throw new IllegalStateException("unexpected mode");
                                    }
                                }
                                default -> throw new IllegalStateException("unexpected option");
                            }
                        }
                        case "session/set_mode" -> {
                            require("saved".equals(session));
                            if ("code".equals(params.get("modeId"))) {
                                send(
                                        json,
                                        Map.of(
                                                "method",
                                                "session/update",
                                                "params",
                                                Map.of(
                                                        "sessionId",
                                                        session,
                                                        "update",
                                                        Map.of(
                                                                "sessionUpdate",
                                                                "current_mode_update",
                                                                "currentModeId",
                                                                "ask"))));
                            } else {
                                require("plan".equals(params.get("modeId")));
                            }
                            reply(json, id, Map.of());
                        }
                        case "session/prompt" -> {
                            require("s2".equals(session));
                            configUpdate(json, "s1", List.of());
                            reply(json, id, Map.of("stopReason", "end_turn"));
                        }
                        case "session/close" -> {
                            Files.writeString(root.resolve("closed-session"), (String) session);
                            error(json, id, -32601);
                        }
                        default -> throw new IllegalStateException("unexpected request");
                    }
                }
            }
        }

        private static List<Map<String, Object>> options(final boolean enabled, final boolean all) {
            final var options = new ArrayList<Map<String, Object>>();
            options.add(model("base"));
            if (all) {
                options.add(Map.of(
                        "id",
                        "effort",
                        "type",
                        "select",
                        "name",
                        "Effort",
                        "category",
                        "thought_level",
                        "currentValue",
                        "low",
                        "options",
                        List.of(Map.of("value", "low", "name", "Low"))));
            }
            options.add(Map.of(
                    "id",
                    "switch",
                    "type",
                    "boolean",
                    "name",
                    "Switch",
                    "category",
                    "_custom",
                    "currentValue",
                    enabled));
            if (all) {
                options.add(Map.of(
                        "id",
                        "policy",
                        "type",
                        "select",
                        "name",
                        "Policy",
                        "category",
                        "mode",
                        "currentValue",
                        "ask",
                        "options",
                        List.of(
                                Map.of("value", "ask", "name", "Ask"),
                                Map.of("value", "code", "name", "Code"),
                                Map.of("value", "plan", "name", "Plan"))));
            }
            return options;
        }

        private static Map<String, Object> model(final String value) {
            return Map.of(
                    "id",
                    "models",
                    "type",
                    "select",
                    "name",
                    "Models",
                    "category",
                    "model",
                    "currentValue",
                    value,
                    "options",
                    List.of(
                            Map.of("group", "Group A", "options", List.of(Map.of("value", "base", "name", "Base"))),
                            Map.of("group", "Group B", "options", List.of(Map.of("value", "other", "name", "Other")))));
        }

        private static void configUpdate(
                final JsonMapper json, final Object session, final List<Map<String, Object>> options) {
            send(
                    json,
                    Map.of(
                            "method",
                            "session/update",
                            "params",
                            Map.of(
                                    "sessionId",
                                    session,
                                    "update",
                                    Map.of("sessionUpdate", "config_option_update", "configOptions", options))));
        }

        private static void reply(final JsonMapper json, final Object id, final Map<String, Object> result) {
            send(json, Map.of("id", id, "result", result));
        }

        private static void error(final JsonMapper json, final Object id, final int code) {
            send(
                    json,
                    Map.of(
                            "id",
                            id,
                            "error",
                            Map.of("code", code, "message", "private peer message", "data", "private peer data")));
        }

        private static void send(final JsonMapper json, final Map<String, Object> message) {
            final var frame = new HashMap<>(message);
            frame.put("jsonrpc", "2.0");
            System.out.println(json.toString(frame));
        }

        private static void require(final boolean condition) {
            if (!condition) {
                throw new IllegalStateException("unexpected request params");
            }
        }
    }
}
