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

import io.yupiik.fusion.json.internal.JsonMapperImpl;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Deterministic Java stdio peer; run as a separate JVM, not on the test process's streams. */
public final class ScriptedAcpPeer {
    private final Map<String, Object> prompts = new HashMap<>();
    private final Map<Object, String> permissions = new HashMap<>();
    private final Map<String, Path> workdirs = new HashMap<>();
    private final List<String> pairing = new ArrayList<>();
    private final Path trace;
    private final String scenario;
    private final JsonMapperImpl json;
    private int sessions;
    private Object deferredOptions;

    private ScriptedAcpPeer(final Path trace, final String scenario, final JsonMapperImpl json) {
        this.trace = trace;
        this.scenario = scenario;
        this.json = json;
    }

    public static void main(final String... args) throws Exception {
        if ("descendant".equals(args[0])) {
            Thread.sleep(60_000);
            return;
        }
        try (final var json = new JsonMapperImpl(List.of(), ignored -> Optional.empty());
                final var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            final var peer = new ScriptedAcpPeer(Path.of(args[0]), args[1], json);
            if ("environment".equals(peer.scenario)) {
                peer.log(Map.of(
                        "codexPath", System.getenv().getOrDefault("CODEX_PATH", ""),
                        "home", System.getenv().getOrDefault("HOME", ""),
                        "javaHomeInherited", System.getenv().containsKey("JAVA_HOME"),
                        "started", ProcessHandle.current().pid()));
            } else {
                peer.log(Map.of(
                        "started",
                        ProcessHandle.current().pid(),
                        "cwd",
                        Path.of("").toRealPath().toString(),
                        "path",
                        System.getenv("PATH"),
                        "javaHomeInherited",
                        System.getenv().containsKey("JAVA_HOME")));
            }
            if ("stuck".equals(peer.scenario)) {
                final var child = new ProcessBuilder(
                                javaExecutable(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                ScriptedAcpPeer.class.getName(),
                                "descendant")
                        .inheritIO()
                        .start();
                peer.log(Map.of("descendant", child.pid()));
                Thread.sleep(60_000);
                return;
            }
            String line;
            while ((line = input.readLine()) != null) {
                final var frame = AcpWire.object(json.fromString(Object.class, line));
                peer.log(frame);
                if (!peer.receive(frame)) {
                    return;
                }
            }
        }
    }

    static String javaExecutable() {
        final var bin = Path.of(System.getProperty("java.home"), "bin");
        final var java = bin.resolve("java");
        return (Files.exists(java) ? java : bin.resolve("java.exe")).toString();
    }

    private final Map<String, Object> shellSelections = new HashMap<>();

    private void acceptInitialSettings(final Map<String, Object> params) {
        if (params.get("configOptions") instanceof List<?> settings) {
            for (final var value : settings) {
                final var setting = AcpWire.object(value);
                shellSelections.put((String) setting.get("configId"), setting.get("value"));
            }
        }
    }

    private static List<Map<String, Object>> shellOptions(final Map<String, Object> current) {
        return List.of(
                shellOption(current, "peer-model", "model", "Peer model", "small", "large"),
                shellOption(current, "reasoning_effort", "thought_level", "Reasoning effort", "low", "high"),
                Map.of(
                        "id",
                        "mode",
                        "category",
                        "mode",
                        "name",
                        "Mode",
                        "type",
                        "select",
                        "currentValue",
                        current.getOrDefault("mode", "agent"),
                        "options",
                        List.of(Map.of("value", "agent", "name", "Auto review"))),
                Map.of(
                        "id",
                        "collaboration_mode",
                        "category",
                        "collaboration_mode",
                        "name",
                        "Collaboration mode",
                        "type",
                        "select",
                        "currentValue",
                        current.getOrDefault("collaboration_mode", "default"),
                        "options",
                        List.of(
                                Map.of("value", "default", "name", "Default"),
                                Map.of("value", "plan", "name", "Plan"))),
                shellOption(current, "peer-color", "custom", "Peer color", "red", "blue"));
    }

    private static Map<String, Object> shellOption(
            final Map<String, Object> current,
            final String id,
            final String category,
            final String name,
            final String initial,
            final String alternative) {
        return Map.of(
                "id",
                id,
                "category",
                category,
                "name",
                name,
                "type",
                "select",
                "currentValue",
                current.getOrDefault(id, initial),
                "options",
                List.of(Map.of("value", initial, "name", initial), Map.of("value", alternative, "name", alternative)));
    }

    private boolean receive(final Map<String, Object> frame) {
        final var id = frame.get("id");
        if (!(frame.get("method") instanceof String method)) {
            final var session = permissions.remove(AcpWire.integer(id));
            if (session != null) {
                final var decision =
                        AcpWire.object(AcpWire.object(frame.get("result")).get("outcome"));
                if (!"cancelled".equals(decision.get("outcome")) || !"quarantine".equals(scenario)) {
                    if ("selected".equals(decision.get("outcome"))) {
                        update(
                                session,
                                "agent_message_chunk",
                                Map.of("content", text(session + ":" + decision.get("optionId"))));
                    }
                    // Dismissing a permission does not cancel the whole prompt. Only the
                    // quarantine scenario intentionally leaves the prompt unanswered.
                    end(session, "end_turn");
                }
            }
            return true;
        }
        final var params = AcpWire.object(frame.get("params"));
        final var session = (String) params.get("sessionId");
        switch (method) {
            case "initialize" -> {
                if ("status-starting".equals(scenario)) {
                    return true; // Stay alive without completing initialization until the test stops the
                    // process.
                }
                if ("flood".equals(scenario)) {
                    System.err.print("x".repeat(1_000_000));
                    System.err.flush();
                }
                final var caps = new HashMap<String, Object>();
                caps.put("close", Map.of());
                if (List.of("resume", "mcp-resume", "options-resume").contains(scenario)) {
                    caps.put("resume", Map.of());
                }
                if (scenario.startsWith("options-")) {
                    caps.put("options", Map.of());
                }
                final var capabilities = new HashMap<String, Object>();
                capabilities.put(
                        "loadSession",
                        List.of("resume", "load", "mcp-resume", "mcp-load").contains(scenario));
                capabilities.put("sessionCapabilities", caps);
                if (scenario.startsWith("quota-")) {
                    capabilities.put("quota", Map.of());
                }
                if (scenario.startsWith("mcp-")) {
                    capabilities.put("mcpCapabilities", Map.of("http", !"mcp-sse".equals(scenario), "sse", true));
                }
                result(
                        id,
                        Map.of(
                                "protocolVersion",
                                "version".equals(scenario) ? 2 : 1,
                                "agentCapabilities",
                                capabilities));
            }
            case "quota/status" -> {
                if (!params.isEmpty()) {
                    error(id, -32602);
                } else if ("quota-auth".equals(scenario)) {
                    error(id, -32000);
                } else if ("quota-read-error".equals(scenario)) {
                    error(id, -32603);
                } else {
                    result(id, accountQuota(21));
                }
            }
            case "session/options" -> {
                if (!scenario.startsWith("options-")) {
                    error(id, -32601);
                } else if ("options-error".equals(scenario) || !params.keySet().equals(Set.of("cwd"))) {
                    error(id, -32602);
                } else if ("options-stalled".equals(scenario)) {
                    deferredOptions = id;
                } else if ("options-reselect".equals(scenario)) {
                    // Finish the old selection's request only after the new selection is querying.
                    if (deferredOptions == null) {
                        deferredOptions = id;
                    } else {
                        result(deferredOptions, Map.of("configOptions", shellOptions(Map.of("peer-model", "large"))));
                        error(id, -32601);
                    }
                } else {
                    result(id, Map.of("configOptions", shellOptions(Map.of())));
                }
            }
            case "session/new" -> {
                if (params.containsKey("configOptions")) {
                    if ("options-reject".equals(scenario) || "options-early-reject".equals(scenario)) {
                        if ("options-early-reject".equals(scenario)) {
                            update("unknown", "available_commands_update", Map.of("availableCommands", List.of()));
                        }
                        error(id, -32602);
                        break;
                    }
                    if ("options-ambiguous".equals(scenario)) {
                        error(id, -32603);
                        break;
                    }
                    acceptInitialSettings(params);
                }
                sessions++;
                if ("auth-required".equals(scenario)) {
                    send(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "error",
                            Map.of(
                                    "code",
                                    1001,
                                    "message",
                                    "private peer message",
                                    "data",
                                    Map.of("detail", "private peer data"))));
                } else if ("single".equals(scenario) && sessions > 1) {
                    error(id, -32602);
                } else {
                    final var assigned = "duplicate".equals(scenario) ? "s1" : "s" + sessions;
                    workdirs.put(assigned, Path.of((String) params.get("cwd")));
                    if (sessions == 1 && "quota-live".equals(scenario)) {
                        notifyQuota(accountQuota(42));
                    }
                    update(
                            assigned,
                            "available_commands_update",
                            Map.of("availableCommands", List.of(Map.of("name", "hello"))));
                    result(
                            id,
                            "shell-controls".equals(scenario) || scenario.startsWith("options-")
                                    ? Map.of("sessionId", assigned, "configOptions", shellOptions(shellSelections))
                                    : Map.of("sessionId", assigned));
                }
            }
            case "session/load", "session/resume" -> {
                if ("expired".equals(session)) {
                    error(id, -32002);
                } else if ("auth".equals(session)) {
                    error(id, -32000);
                } else {
                    update(session, "agent_message_chunk", Map.of("content", text("duplicate history")));
                    update(session, "notice", Map.of("severity", "error", "title", "duplicate notice"));
                    update(session, "session_info_update", Map.of("title", "duplicate title"));
                    update(
                            session,
                            "available_commands_update",
                            Map.of("availableCommands", List.of(Map.of("name", "hello"))));
                    request(id, "session/request_permission", permission(session));
                    acceptInitialSettings(params);
                    result(
                            id,
                            "options-resume".equals(scenario)
                                    ? Map.of("configOptions", shellOptions(shellSelections))
                                    : Map.of());
                }
            }
            case "session/set_config_option" -> {
                if (!"shell-controls".equals(scenario)) {
                    error(id, -32601);
                } else {
                    shellSelections.put((String) params.get("configId"), params.get("value"));
                    result(id, Map.of("configOptions", shellOptions(shellSelections)));
                }
            }
            case "session/prompt" -> {
                if ("options-stalled".equals(scenario) && deferredOptions != null) {
                    result(deferredOptions, Map.of("configOptions", shellOptions(Map.of("peer-model", "large"))));
                    deferredOptions = null;
                }
                prompts.put(session, id);
                final var prompt = (String) AcpWire.object(((List<?>) params.get("prompt")).getFirst())
                        .get("text");
                switch (prompt) {
                    case "feedback" -> feedback(session);
                    case "late-tools", "late-tools-eof" -> {
                        for (final var call : List.of("a", "b", "missing")) {
                            update(
                                    session,
                                    "tool_call",
                                    Map.of("toolCallId", call, "title", "Run command", "status", "in_progress"));
                        }
                        update(
                                session,
                                "tool_call_update",
                                Map.of(
                                        "toolCallId",
                                        "missing",
                                        "content",
                                        List.of(Map.of("type", "content", "content", text("partial output")))));
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        end(session, "end_turn");
                        update(session, "agent_message_chunk", Map.of("content", text("late transcript")));
                        update(session, "tool_call_update", Map.of("toolCallId", "orphan", "status", "completed"));
                        update(
                                "unknown-session",
                                "tool_call_update",
                                Map.of("toolCallId", "missing", "status", "completed"));
                        update(
                                session,
                                "tool_call_update",
                                Map.of(
                                        "toolCallId",
                                        "b",
                                        "title",
                                        "Updated title",
                                        "status",
                                        "completed",
                                        "content",
                                        List.of(
                                                Map.of("type", "content", "content", text("terminal output")),
                                                Map.of(
                                                        "type",
                                                        "diff",
                                                        "path",
                                                        workdirs.get(session)
                                                                .resolve("late.txt")
                                                                .toString(),
                                                        "newText",
                                                        "x"))));
                        update(session, "tool_call_update", Map.of("toolCallId", "b", "status", "failed"));
                        update(session, "tool_call_update", Map.of("toolCallId", "a", "status", "failed"));
                        if ("late-tools-eof".equals(prompt)) {
                            System.exit(0);
                        }
                    }
                    case "after-late-tools" -> {
                        update(session, "tool_call_update", Map.of("toolCallId", "missing", "status", "completed"));
                        update(
                                session,
                                "tool_call_update",
                                Map.of("toolCallId", "fresh", "title", "Completion only", "status", "completed"));
                        update(session, "agent_message_chunk", Map.of("content", text("next done")));
                        end(session, "end_turn");
                    }
                    case "idle-feedback" -> {
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        end(session, "end_turn");
                        update(session, "agent_message_chunk", Map.of("content", text("late transcript")));
                        update("unknown-session", "notice", Map.of("severity", "error", "title", "foreign notice"));
                        update(
                                session,
                                "notice",
                                Map.of(
                                        "severity",
                                        "error",
                                        "title",
                                        "Idle <error>",
                                        "description",
                                        "registered-secret\n[x](https://example.com)\u001b"));
                        update(session, "session_info_update", Map.of("updatedAt", "private timestamp"));
                        update(
                                session,
                                "available_commands_update",
                                Map.of(
                                        "availableCommands",
                                        List.of(Map.of("name", "next"), Map.of("name", "bad name"))));
                        update(
                                session,
                                "session_info_update",
                                Map.of(
                                        "title",
                                        "Remote\n<topic> registered-secret",
                                        "_meta",
                                        Map.of("detail", "private metadata")));
                    }
                    case "/next" -> {
                        update(session, "agent_message_chunk", Map.of("content", text("next done")));
                        end(session, "end_turn");
                        update(session, "available_commands_update", Map.of("availableCommands", List.of()));
                        update(session, "notice", Map.of("severity", "warning", "title", "Commands cleared"));
                    }
                    case "max_tokens", "max_turn_requests", "refusal", "cancelled" -> {
                        update(session, "agent_message_chunk", Map.of("content", text("partial reply")));
                        end(session, prompt);
                    }
                    case "prompt-error" -> {
                        prompts.remove(session);
                        send(Map.of(
                                "jsonrpc",
                                "2.0",
                                "id",
                                id,
                                "error",
                                Map.of(
                                        "code",
                                        -32603,
                                        "message",
                                        "private error",
                                        "data",
                                        Map.of("token", "private data"))));
                    }
                    case "eof" -> {
                        return false;
                    }
                    case "oversize" -> System.out.print("x".repeat(8 * 1024 * 1024 + 1));
                    case "malformed" -> System.out.print("{not-json}\n");
                    case "invalid-utf8" -> System.out.writeBytes(new byte[] {(byte) 0xc3, '\n'});
                    case "quota-clear", "quota-update" -> {
                        end(session, "end_turn");
                        notifyQuota("quota-clear".equals(prompt) ? Map.of("pools", List.of()) : accountQuota(68));
                    }
                    case "quota-exceeded" -> {
                        prompts.remove(session);
                        send(Map.of(
                                "jsonrpc",
                                "2.0",
                                "id",
                                id,
                                "error",
                                Map.of(
                                        "code",
                                        -32003,
                                        "message",
                                        "Account quota exceeded",
                                        "data",
                                        Map.of(
                                                "poolId",
                                                "codex",
                                                "meterId",
                                                "secondary",
                                                "resetsAt",
                                                "2026-10-06T18:00:00Z"))));
                    }
                    case "per-call", "per-call-again" -> {
                        final var measured = Map.of(
                                "totalTokens",
                                50,
                                "inputTokens",
                                40,
                                "outputTokens",
                                10,
                                "cachedReadTokens",
                                30,
                                "cachedWriteTokens",
                                2,
                                "thoughtTokens",
                                4);
                        update(session, "token_usage", Map.of("usage", measured));
                        update("unknown-session", "token_usage", Map.of("usage", measured));
                        if ("per-call".equals(prompt)) {
                            update(session, "token_usage", Map.of("usage", measured));
                        }
                        result(
                                id,
                                Map.of(
                                        "stopReason",
                                        "end_turn",
                                        "usage",
                                        measured,
                                        "_meta",
                                        Map.of("quota", Map.of("token_count", measured))));
                        prompts.remove(session);
                    }
                    case "legacy-fallback" -> {
                        update(session, "token_usage", Map.of("usage", Map.of("inputTokens", 99)));
                        result(
                                id,
                                Map.of(
                                        "stopReason",
                                        "end_turn",
                                        "usage",
                                        Map.of(
                                                "inputTokens",
                                                8,
                                                "outputTokens",
                                                10,
                                                "totalTokens",
                                                50,
                                                "cachedReadTokens",
                                                30,
                                                "cachedWriteTokens",
                                                2,
                                                "thoughtTokens",
                                                4)));
                        prompts.remove(session);
                    }
                    case "usage", "usage-next" -> {
                        final var first = "usage".equals(prompt);
                        update(
                                session,
                                "usage_update",
                                Map.of(
                                        "used",
                                        first ? 250 : 100,
                                        "size",
                                        1000,
                                        "cost",
                                        Map.of("amount", 0.045, "currency", "USD")));
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        prompts.remove(session);
                        result(
                                id,
                                Map.of(
                                        "stopReason",
                                        "end_turn",
                                        "usage",
                                        Map.of(
                                                "inputTokens",
                                                first ? 120 : 180,
                                                "outputTokens",
                                                first ? 30 : 40,
                                                "totalTokens",
                                                first ? 150 : 220,
                                                "cachedReadTokens",
                                                15,
                                                "cachedWriteTokens",
                                                7,
                                                "thoughtTokens",
                                                3)));
                    }
                    case "codex-usage", "codex-usage-next" -> {
                        final var first = "codex-usage".equals(prompt);
                        update(session, "usage_update", Map.of("used", first ? 250 : 100, "size", 1000));
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        prompts.remove(session);
                        final var count = Map.of(
                                "inputTokens", first ? 24 : 5,
                                "outputTokens", first ? 10 : 9,
                                "totalTokens", first ? 250 : 100,
                                "cachedInputTokens", first ? 200 : 80,
                                "cacheWriteInputTokens", first ? 16 : 6,
                                "reasoningOutputTokens", 3);
                        final var quota = Map.of(
                                "token_count",
                                count,
                                "model_usage",
                                List.of(Map.of("model", "small", "token_count", count)));
                        if (first) {
                            result(
                                    id,
                                    Map.of(
                                            "stopReason", "end_turn",
                                            "_meta", Map.of("quota", quota),
                                            "usage",
                                                    Map.of(
                                                            "inputTokens", 24,
                                                            "outputTokens", 10,
                                                            "totalTokens", 250,
                                                            "cachedReadTokens", 200,
                                                            "cachedWriteTokens", 16,
                                                            "thoughtTokens", 3)));
                        } else {
                            result(id, Map.of("stopReason", "end_turn", "_meta", Map.of("quota", quota)));
                        }
                    }
                    case "usage-malformed" -> {
                        update(session, "usage_update", Map.of("used", 75, "size", 0));
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        prompts.remove(session);
                        result(id, Map.of("stopReason", "end_turn", "usage", Map.of("inputTokens", 900)));
                    }
                    case "usage-context-only" -> {
                        update(session, "usage_update", Map.of("used", 0, "size", 1000));
                        update(session, "agent_message_chunk", Map.of("content", text("done")));
                        end(session, "end_turn");
                    }
                    case "pair" -> {
                        pairing.add(session);
                        if (pairing.size() == 2) {
                            for (final var paired : pairing) {
                                update(paired, "tool_call", Map.of("toolCallId", "same-tool-id", "title", paired));
                                update(paired, "agent_message_chunk", Map.of("content", text(paired + ":first")));
                            }
                            for (final var paired : pairing) {
                                final var promptId = prompts.get(paired);
                                permissions.put(AcpWire.integer(promptId), paired);
                                request(promptId, "session/request_permission", permission(paired));
                            }
                            request("unknown", "fs/read_text_file", Map.of("sessionId", session));
                            send(Map.of("jsonrpc", "2.0", "method", "unknown/notification", "params", Map.of()));
                            pairing.clear();
                        }
                    }
                    case "permission" -> {
                        permissions.put(AcpWire.integer(id), session);
                        request(id, "session/request_permission", permission(session));
                    }
                    default -> {
                        update(session, "agent_message_chunk", Map.of("content", text(prompt)));
                        end(session, "end_turn");
                    }
                }
                System.out.flush();
            }
            case "session/cancel" -> {
                request("late-" + session, "session/request_permission", permission(session));
                if (!"quarantine".equals(scenario)) {
                    end(session, "cancelled");
                }
            }
            case "session/close" -> result(id, Map.of());
            default -> throw new IllegalStateException("unexpected peer method: " + method);
        }
        return true;
    }

    private static Map<String, Object> accountQuota(final int percent) {
        return Map.of(
                "pools",
                List.of(
                        Map.of(
                                "poolId",
                                "codex",
                                "label",
                                "Codex",
                                "state",
                                "available",
                                "meters",
                                List.of(Map.of(
                                        "meterId",
                                        "primary",
                                        "label",
                                        "Weekly limit",
                                        "usedPercent",
                                        percent,
                                        "window",
                                        "P7D",
                                        "resetsAt",
                                        "2026-10-06T18:00:00Z"))),
                        Map.of(
                                "poolId",
                                "credits",
                                "meters",
                                List.of(
                                        Map.of("meterId", "balance", "unit", "credits", "remaining", 8.5),
                                        Map.of(
                                                "meterId",
                                                "spend_cap",
                                                "label",
                                                "Monthly spend limit",
                                                "window",
                                                "P1M",
                                                "unit",
                                                "USD",
                                                "used",
                                                1.25,
                                                "limit",
                                                15)))));
    }

    private void notifyQuota(final Map<String, Object> snapshot) {
        send(Map.of("jsonrpc", "2.0", "method", "quota/status_update", "params", snapshot));
    }

    private void feedback(final String session) {
        final var workdir = workdirs.get(session);
        update(
                session,
                "notice",
                Map.of(
                        "severity",
                        "error",
                        "title",
                        "Still\u001b[0m working <now>",
                        "description",
                        "registered-secret ![x](https://example.invalid)",
                        "_meta",
                        Map.of("ignored", "private metadata")));
        update(session, "notice", Map.of("severity", "_custom", "title", "Future notice"));
        update(session, "plan", Map.of("entries", List.of(Map.of("content", "Check tests", "status", "pending"))));
        update(session, "plan", Map.of("entries", List.of(Map.of("content", "Check tests", "status", "in_progress"))));
        update(session, "plan", Map.of("entries", List.of(Map.of("content", "Check tests", "status", "completed"))));
        update(session, "plan", Map.of("entries", List.of()));
        update(
                session,
                "subagent_update",
                Map.of(
                        "sessionId",
                        "private child id",
                        "title",
                        "Reviewer",
                        "description",
                        "private task",
                        "state",
                        Map.of("state", "running")));
        update("private child id", "agent_message_chunk", Map.of("content", text("private child reply")));
        update(session, "session_message_chunk", Map.of("messageId", "opaque", "content", text("private handoff")));
        update(
                session,
                "subagent_update",
                Map.of("sessionId", "private child id", "state", Map.of("state", "idle", "stopReason", "end_turn")));
        update(session, "compaction_update", Map.of("compactionId", "private compaction id", "status", "in_progress"));
        update(
                session,
                "compaction_summary_chunk",
                Map.of("compactionId", "private compaction id", "content", text("private digest")));
        for (int i = 0; i < 2; i++) {
            update(
                    session,
                    "compaction_update",
                    Map.of(
                            "compactionId",
                            "private compaction id",
                            "status",
                            "completed",
                            "summary",
                            List.of(text("private replacement"))));
            update(session, "agent_message_chunk", Map.of("content", Map.of("type", "image", "data", "private image")));
        }
        update(session, "user_message_chunk", Map.of("content", text("private echo")));
        update(session, "agent_thought_chunk", Map.of("content", text("private thought")));
        final var hidden = Map.of(
                "type",
                "text",
                "text",
                "private agent-only text",
                "annotations",
                Map.of("audience", List.of("assistant")));
        update(session, "agent_message_chunk", Map.of("content", hidden));
        update(
                session,
                "tool_call",
                Map.of(
                        "toolCallId",
                        "one",
                        "title",
                        "Read",
                        "status",
                        "pending",
                        "rawInput",
                        Map.of("token", "private input"),
                        "content",
                        List.of(
                                Map.of(
                                        "type",
                                        "diff",
                                        "path",
                                        workdir.resolve("stale.txt").toString(),
                                        "newText",
                                        "private old diff"),
                                Map.of("type", "content", "content", text("private old output")))));
        update(session, "tool_call_update", Map.of("toolCallId", "one", "status", "in_progress", "content", List.of()));
        update(session, "tool_call_update", Map.of("toolCallId", "one", "status", "completed"));
        update(
                session,
                "tool_call",
                Map.of(
                        "toolCallId",
                        "two",
                        "title",
                        "Edit",
                        "content",
                        List.of(
                                Map.of("type", "content", "content", hidden),
                                Map.of(
                                        "type",
                                        "content",
                                        "content",
                                        Map.of("type", "resource_link", "uri", "private uri")),
                                Map.of("type", "terminal", "terminalId", "private terminal id"),
                                Map.of("type", "session", "sessionId", "private child id"),
                                Map.of(
                                        "type",
                                        "diff",
                                        "path",
                                        workdir.resolve("edited.txt").toString(),
                                        "newText",
                                        "registered-secret"),
                                Map.of(
                                        "type",
                                        "diff",
                                        "path",
                                        "not-absolute.txt",
                                        "newText",
                                        "private relative diff"))));
        update(
                session,
                "tool_call_update",
                Map.of("toolCallId", "two", "status", "failed", "rawOutput", "private raw output"));
        update(session, "tool_call", Map.of("toolCallId", "three", "title", "Unsettled"));
        update(session, "agent_message_chunk", Map.of("content", text("Canonical <reply>")));
        end(session, "end_turn");
    }

    private void end(final String session, final String reason) {
        final var id = prompts.remove(session);
        if (id != null) {
            result(id, Map.of("stopReason", reason));
        }
    }

    private Map<String, Object> permission(final String session) {
        if ("persistent".equals(scenario)) {
            return Map.of(
                    "sessionId",
                    session,
                    "toolCall",
                    Map.of("toolCallId", "same-tool-id", "title", "Run tests"),
                    "options",
                    List.of(
                            Map.of("optionId", "always-opaque", "name", "Allow", "kind", "allow_always"),
                            Map.of("optionId", "once-opaque", "name", "Allow", "kind", "allow_once")));
        }
        return Map.of(
                "sessionId",
                session,
                "toolCall",
                Map.of("toolCallId", "same-tool-id"),
                "options",
                List.of(
                        Map.of("optionId", "yes", "name", "Allow", "kind", "allow_once"),
                        Map.of("optionId", "no", "name", "Reject", "kind", "reject_once")));
    }

    private void update(final String session, final String kind, final Map<String, Object> data) {
        final var update = new HashMap<>(data);
        update.put("sessionUpdate", kind);
        send(Map.of(
                "jsonrpc",
                "2.0",
                "method",
                "session/update",
                "params",
                Map.of("sessionId", session, "update", update)));
    }

    private static Map<String, Object> text(final String value) {
        return Map.of("type", "text", "text", value);
    }

    private void request(final Object id, final String method, final Map<String, Object> params) {
        send(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
    }

    private void result(final Object id, final Object result) {
        send(Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private void error(final Object id, final int code) {
        send(Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", "not for display")));
    }

    private void send(final Object frame) {
        System.out.println(json.toString(frame));
        System.out.flush();
    }

    private void log(final Object frame) throws IOException {
        Files.writeString(trace, json.toString(frame) + '\n', StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
