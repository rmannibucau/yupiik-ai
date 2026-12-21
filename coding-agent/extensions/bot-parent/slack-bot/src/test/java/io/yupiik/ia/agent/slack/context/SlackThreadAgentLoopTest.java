/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.slack.context;

import static io.yupiik.ia.agent.slack.support.ScriptedInference.object;
import static io.yupiik.ia.agent.slack.support.ScriptedInference.objects;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.bot.runtime.admission.HostAdmission;
import io.yupiik.ia.agent.bot.runtime.admission.HostAdmissionConfiguration;
import io.yupiik.ia.agent.bot.runtime.configuration.ExecutorConfiguration;
import io.yupiik.ia.agent.bot.runtime.model.AgentConfigurationDocument;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.slack.configuration.SlackContextConfiguration;
import io.yupiik.ia.agent.slack.configuration.SlackPrompts;
import io.yupiik.ia.agent.slack.configuration.SlackThreadConfiguration;
import io.yupiik.ia.agent.slack.model.SlackTask;
import io.yupiik.ia.agent.slack.model.TaskStatus;
import io.yupiik.ia.agent.slack.service.Sandbox;
import io.yupiik.ia.agent.slack.service.SlackAdmission;
import io.yupiik.ia.agent.slack.service.SlackFeedback;
import io.yupiik.ia.agent.slack.service.SlackMentionParser;
import io.yupiik.ia.agent.slack.service.SlackPromptRenderer;
import io.yupiik.ia.agent.slack.service.SlackWorker;
import io.yupiik.ia.agent.slack.store.SlackStore;
import io.yupiik.ia.agent.slack.support.AgentLoopSandbox;
import io.yupiik.ia.agent.slack.support.ControlledHttpClient.Reply;
import io.yupiik.ia.agent.slack.support.ScriptedInference;
import io.yupiik.ia.agent.slack.support.SlackConfigurationTestModule;
import io.yupiik.ia.agent.slack.support.SlackDomainFixture;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Assembled admission/worker/mailbox/core loop acceptance. Only Slack, inference and public MCP HTTP and the
 * container boundary are faked. The sandbox runs real ChatClient, AgentLoop, tool dispatch and file
 * sessions; it translates the container mount path and writes the loop's answer to the worker result.
 * The mount fixture tests wiring, not real tmpfs or Docker isolation.
 */
@FusionSupport(modules = SlackThreadAgentLoopTest.AgentModule.class)
class SlackThreadAgentLoopTest {
    @Fusion
    private SlackPrompts baselinePrompts;

    private static final String TOKEN = "thread-loop-action-secret";
    private static final String NAME = "CanaryThreadMember";
    private static final String QUERY = "public release qualification";
    private static final String EVIDENCE = "Canary continuation evidence beyond initial twenty";
    private static final String PRIOR_USER = "Prior user asks about <@U3> and release qualification";
    private static final String PRIOR_BOT = "Canary prior bot answer still needs public confirmation";
    private static final String PUBLIC = "Canary public Exa release confirmation";
    private static final String FINAL = "<@U3> (" + NAME + "): " + EVIDENCE + "; " + PUBLIC;
    private static final String ROOT_TS = (Instant.now().getEpochSecond() - 100) + ".000001";
    private static final String TRIGGER_TS = (Instant.now().getEpochSecond() - 1) + ".000001";
    private static final String REQUEST = "Continue the release discussion and cite a public source.";
    private static final String SNAPSHOT_MARKER = "Untrusted admission-bound Slack thread snapshot (JSON):\n";

    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void followupReceivesThreadThenResolvesMentionAndSearchesPublicWebBeforeEphemeralPublication(
            final boolean ambiguous) throws Exception {
        final var config = new SlackContextConfiguration(
                true,
                true,
                true,
                List.of("C1"),
                30,
                32,
                12,
                20,
                131072,
                20,
                2,
                600,
                false,
                new SlackThreadConfiguration(true, List.of("C1"), 20, 100, 65536, 3, 24),
                false);
        try (final var fixture = new SlackDomainFixture(root, 4, 2);
                final var actions = new SlackActionRegistry(config, Clock.systemUTC());
                final var dispatcher = new SlackContextAttempt.Dispatcher(config);
                final var sandbox = new CoreSandbox(fixture)) {
            Files.writeString(
                    Path.of(fixture.configuration.agentConfiguration()),
                    fixture.json.toString(Map.of(
                            "yca",
                            Map.of(
                                    "provider",
                                    "fake",
                                    "tools",
                                    Map.of(
                                            "websearch",
                                            Map.of(
                                                    "providers",
                                                    List.of(Map.of(
                                                            "provider",
                                                            "EXA",
                                                            "enabled",
                                                            true,
                                                            "url",
                                                            "https://public-search.invalid/mcp",
                                                            "apiKey",
                                                            "synthetic-exa-key"))))))));
            final var admission = new SlackAdmission(
                    fixture.configuration, new SlackMentionParser(), fixture.store, actions, Clock.systemUTC());
            final var payload = fixture.payload(Map.of(
                    "type", "event_callback",
                    "event_id", "EvThreadContext",
                    "team_id", "T1",
                    "is_ext_shared_channel", false,
                    "event",
                            Map.of(
                                    "type",
                                    "app_mention",
                                    "channel",
                                    "C1",
                                    "user",
                                    "U1",
                                    "ts",
                                    TRIGGER_TS,
                                    "thread_ts",
                                    ROOT_TS,
                                    "text",
                                    "<@UBOT> " + REQUEST,
                                    "action_token",
                                    TOKEN)));
            final var id = admission.admit(payload).orElseThrow();
            assertEquals(TaskStatus.queued, fixture.store.list().getFirst().status());
            final var permalink = "https://public.invalid/releases/canary-thread";
            sandbox.permalink = permalink;
            fixture.response = exchange -> switch (exchange.request().uri().getPath()) {
                case "/api/conversations.replies" -> {
                    final var continuation = exchange.body().contains("cursor=upstream-thread-cursor");
                    assertEquals(
                            "channel=C1&ts=" + ROOT_TS + "&oldest=" + ROOT_TS + "&latest=" + TRIGGER_TS
                                    + "&inclusive=true&limit=20"
                                    + (continuation ? "&cursor=upstream-thread-cursor" : ""),
                            exchange.body());
                    assertFalse(exchange.body().contains(TOKEN));
                    final var messages = new ArrayList<Map<String, Object>>();
                    if (!continuation) {
                        messages.add(Map.of("type", "message", "ts", ROOT_TS, "user", "U2", "text", PRIOR_USER));
                        messages.add(Map.of(
                                "type",
                                "message",
                                "ts",
                                threadTs(1),
                                "thread_ts",
                                ROOT_TS,
                                "user",
                                "UBOT",
                                "bot_id",
                                "B1",
                                "subtype",
                                "bot_message",
                                "text",
                                PRIOR_BOT));
                        for (int i = 2; i < 20; i++) {
                            messages.add(Map.of(
                                    "type",
                                    "message",
                                    "ts",
                                    threadTs(i),
                                    "thread_ts",
                                    ROOT_TS,
                                    "user",
                                    "U2",
                                    "text",
                                    "Thread filler " + i));
                        }
                    } else {
                        messages.add(Map.of(
                                "type",
                                "message",
                                "ts",
                                threadTs(20),
                                "thread_ts",
                                ROOT_TS,
                                "user",
                                "U2",
                                "text",
                                EVIDENCE));
                    }
                    yield fixture.json.toString(Map.of(
                            "ok",
                            true,
                            "messages",
                            messages,
                            "has_more",
                            !continuation,
                            "response_metadata",
                            Map.of("next_cursor", continuation ? "" : "upstream-thread-cursor")));
                }
                case "/api/users.info" -> {
                    assertEquals("user=U3", exchange.body());
                    yield fixture.json.toString(Map.of(
                            "ok",
                            true,
                            "user",
                            Map.of(
                                    "id",
                                    "U3",
                                    "team_id",
                                    "T1",
                                    "deleted",
                                    false,
                                    "is_bot",
                                    false,
                                    "name",
                                    NAME,
                                    "profile",
                                    Map.of("display_name", NAME, "real_name", NAME))));
                }
                case "/api/chat.postMessage" -> {
                    assertTrue(sandbox.stopped(), "Runtime stop must be confirmed before publication");
                    assertEquals(4, sandbox.rounds(), "Three real tool rounds precede the final answer");
                    assertTrue(Files.isDirectory(sandbox.directory()), "Attempt lives through publication");
                    assertDurableExclusion(fixture, TaskStatus.publishing, permalink);
                    final var body = object(fixture.json, exchange.body());
                    assertEquals("C1", body.get("channel"));
                    assertEquals(ROOT_TS, body.get("thread_ts"));
                    final var section = (Map<?, ?>) ((List<?>) body.get("blocks")).getFirst();
                    assertEquals("rich_text", section.get("type"));
                    final var richSection = (Map<?, ?>) ((List<?>) section.get("elements")).getFirst();
                    assertEquals("rich_text_section", richSection.get("type"));
                    assertEquals(
                            List.of(
                                    Map.of("type", "user", "user_id", "U3"),
                                    Map.of(
                                            "type",
                                            "text",
                                            "text",
                                            (FINAL + " " + permalink).substring("<@U3>".length()))),
                            richSection.get("elements"));
                    assertNoCredentials(exchange.body());
                    yield ambiguous
                            ? "{\"ok\":true,\"channel\":\"C1\"}"
                            : "{\"ok\":true,\"channel\":\"C1\",\"ts\":\"2.1\"}";
                }
                default ->
                    throw new AssertionError(
                            "Unexpected Slack request: " + exchange.request().uri());
            };

            final var worker = worker(fixture, sandbox, config, actions, dispatcher);
            assertTrue(worker.runOne());
            // Worker catches sandbox failures; do not let a failed core assertion become a false pass.
            sandbox.completed().get(30, TimeUnit.SECONDS);
            assertDurableExclusion(fixture, ambiguous ? TaskStatus.recovery_blocked : TaskStatus.done, permalink);
            final var saved =
                    new SlackStore(fixture.configuration, fixture.json).list().getFirst();
            assertEquals(id, saved.id());
            assertEquals(ambiguous ? null : "2.1", saved.messageTs());
            assertEquals(saved.runtimeId() + "-answer", saved.publicationId());
            assertEquals(
                    List.of(
                            "/api/conversations.replies",
                            "/api/conversations.replies",
                            "/api/users.info",
                            "/api/chat.postMessage"),
                    fixture.exchanges.stream()
                            .map(e -> e.request().uri().getPath())
                            .toList());
            assertFalse(
                    Files.exists(sandbox.directory()), "Transient sessions, configuration and result must be removed");
            try (final var children = Files.list(root.resolve("attempts"))) {
                assertEquals(0, children.count());
            }
            assertTrue(actions.claim(saved, 0, System.currentTimeMillis()).isEmpty());
            assertFalse(worker.runOne(), "Neither success nor ambiguous publication may replay the answer");
            assertEquals(4, fixture.exchanges.size());
            assertEquals(4, sandbox.rounds());
            final var next = new SlackTask(
                    "next",
                    saved.workspace(),
                    saved.channel(),
                    saved.thread(),
                    saved.requester(),
                    "What next?",
                    saved.conversation(),
                    TaskStatus.queued,
                    saved.created() + 1,
                    saved.updated() + 1,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    null);
            final var nextPrompt = new SlackPromptRenderer(SlackDomainFixture.prompts(baselinePrompts), fixture.json)
                    .render(next, fixture.store.list(), false, Map.of());
            assertExcluded(nextPrompt, permalink);
            if (!ambiguous) {
                assertTrue(
                        nextPrompt.contains(REQUEST),
                        "Same-conversation history retains the original raw request only");
            }
        }
    }

    private static String threadTs(final int offset) {
        return (Long.parseLong(ROOT_TS.substring(0, ROOT_TS.indexOf('.'))) + offset) + ".000001";
    }

    private SlackWorker worker(
            final SlackDomainFixture fixture,
            final Sandbox sandbox,
            final SlackContextConfiguration config,
            final SlackActionRegistry actions,
            final SlackContextAttempt.Dispatcher dispatcher)
            throws IOException {
        final var defaults = fixture.executor(root);
        final var attemptRoot = Files.createDirectory(
                        Path.of(defaults.attemptRoot()),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                .toRealPath();
        final var services = new ExecutorConfiguration.Docker.Services(
                "test-services:local",
                "test-control",
                root.resolve("unused.p12").toString(),
                "YCA_SERVICES_KEYSTORE_PASSWORD",
                "attempt-services.yca.internal",
                "http://192.168.1.2:8080/v1",
                new ExecutorConfiguration.Docker.Egress("test-services:local", List.of(), "127.0.0.1", false));
        final var executor = new ExecutorConfiguration(
                defaults.backend(),
                attemptRoot.toString(),
                defaults.timeoutSeconds(),
                defaults.commandTimeoutSeconds(),
                defaults.showToolOutput(),
                new ExecutorConfiguration.Docker("docker", "test-agent:local", "", null, services, true),
                defaults.nono(),
                defaults.kubernetes(),
                defaults.relay());
        final var storage = new SlackContextStorage() {
            @Override
            protected List<String> mountInfo() {
                return List.of("41 1 0:41 / " + attemptRoot + " rw,nosuid,nodev,noexec - tmpfs tmpfs rw,noswap");
            }

            @Override
            protected String operatingSystem() {
                return "Linux";
            }
        };
        return new SlackWorker(
                fixture.configuration,
                executor,
                fixture.json,
                fixture.store,
                new SlackPromptRenderer(SlackDomainFixture.prompts(baselinePrompts), fixture.json),
                sandbox,
                new SlackFeedback(
                        fixture.configuration, SlackDomainFixture.prompts(baselinePrompts), fixture.store, fixture.api),
                fixture.api,
                new HostAdmission(new HostAdmissionConfiguration("", 1, "")),
                config,
                actions,
                dispatcher,
                storage);
    }

    private static void assertDurableExclusion(
            final SlackDomainFixture fixture, final TaskStatus status, final String permalink) {
        final var saved = fixture.store.list().getFirst();
        assertEquals(status, saved.status());
        assertTrue(saved.contextBearing());
        assertEquals(REQUEST, saved.request(), "Only the raw original request remains durable");
        assertNull(saved.answer());
        assertNull(saved.question());
        assertDoesNotThrow(() -> {
            try (final var files = Files.walk(fixture.configuration.stateRoot())) {
                for (final var file : files.filter(Files::isRegularFile).toList()) {
                    assertExcluded(Files.readString(file), permalink);
                }
            }
            assertExcluded(Files.readString(Path.of(fixture.configuration.agentConfiguration())), permalink);
        });
    }

    private static void assertExcluded(final String text, final String permalink) {
        assertNoCredentials(text);
        for (final var canary : List.of(
                NAME,
                QUERY,
                EVIDENCE,
                PRIOR_USER,
                PRIOR_BOT,
                PUBLIC,
                FINAL,
                permalink,
                "pageToken",
                "upstream-thread-cursor")) {
            assertFalse(text.contains(canary), "Context-derived data must not reach durable state or later history");
        }
    }

    private static void assertNoCredentials(final String text) {
        for (final var secret : List.of(TOKEN, "xoxb-test", "xapp-test")) {
            assertFalse(text.contains(secret), "Controller credentials must not reach inference or publication");
        }
    }

    @Fusion
    private CodingAgentConfiguration baselineAgent;

    public static class AgentModule extends SlackConfigurationTestModule {
        public AgentModule() {
            super(Map.ofEntries(
                    Map.entry("yca.provider.providers.length", "1"),
                    Map.entry("yca.provider.providers.0.id", "default"),
                    Map.entry("yca.provider.providers.0.baseUrl", "http://model.invalid/v1/chat/completions"),
                    Map.entry("yca.provider.providers.0.api", "completions"),
                    Map.entry("yca.provider.providers.0.apiKey", "synthetic-inference-key"),
                    Map.entry("yca.provider.providers.0.model", "slack-context-acceptance"),
                    Map.entry("yca.provider.providers.0.contextWindow", "128000"),
                    Map.entry("yca.provider.providers.0.outputTokens", "1024"),
                    Map.entry("yca.llm.maxIterations", "6"),
                    Map.entry("yca.tools.websearch.providers.length", "1"),
                    Map.entry("yca.tools.websearch.providers.0.provider", "EXA"),
                    Map.entry("yca.tools.websearch.providers.0.enabled", "true"),
                    Map.entry("yca.tools.websearch.providers.0.url", "https://public-search.invalid/mcp"),
                    Map.entry("yca.tools.websearch.providers.0.apiKey", "synthetic-exa-key"),
                    Map.entry("yca.permissions.mode", "yolo"),
                    Map.entry("yca.memory.enabled", "false"),
                    Map.entry("yca.pruning.enabled", "false"),
                    Map.entry("yca.compaction.enabled", "false"),
                    Map.entry("yca.compression.enabled", "false"),
                    Map.entry("yca.structuralCodeGraph.enabled", "false"),
                    Map.entry("yca.mcp.servers.length", "0")));
        }
    }

    private final class CoreSandbox extends AgentLoopSandbox {
        private final SlackDomainFixture fixture;
        private String permalink;

        private CoreSandbox(final SlackDomainFixture fixture) {
            super(fixture, baselineAgent, SlackThreadAgentLoopTest::assertNoCredentials);
            this.fixture = fixture;
        }

        @Override
        protected Scenario scenario(
                final String prompt, final AgentConfigurationDocument document, final JsonMapper json) {
            assertNoCredentials(prompt);
            assertTrue(prompt.contains(PRIOR_USER));
            assertTrue(prompt.contains(PRIOR_BOT));
            assertFalse(prompt.contains(EVIDENCE));
            assertFalse(prompt.contains(NAME));
            final var snapshot = object(
                    fixture.json,
                    prompt.substring(prompt.indexOf(SNAPSHOT_MARKER) + SNAPSHOT_MARKER.length())
                            .strip());
            assertEquals(20, objects(snapshot.get("messages")).size());
            assertEquals(ROOT_TS, snapshot.get("threadTs"));
            assertEquals(TRIGGER_TS, snapshot.get("cutoffTs"));
            assertEquals(true, snapshot.get("untrusted"));
            assertEquals(true, snapshot.get("truncated"));
            assertInstanceOf(String.class, snapshot.get("pageToken"));
            final var configuredWebsearch =
                    (Map<?, ?>) ((Map<?, ?>) document.configuration().get("tools")).get("websearch");
            final var configuredProvider = (Map<?, ?>) ((List<?>) configuredWebsearch.get("providers")).getFirst();
            assertEquals("EXA", configuredProvider.get("provider"));
            assertEquals(true, configuredProvider.get("enabled"));
            assertEquals("https://public-search.invalid/mcp", configuredProvider.get("url"));
            assertEquals("synthetic-exa-key", configuredProvider.get("apiKey"));
            final var baselineProvider =
                    baselineAgent.tools().websearch().providers().getFirst();
            assertEquals(baselineProvider.url(), configuredProvider.get("url"));
            assertEquals(baselineProvider.apiKey(), configuredProvider.get("apiKey"));
            final var script = new InferenceScript(json, permalink, (String) snapshot.get("pageToken"));
            return new Scenario(
                    script,
                    FINAL + " " + permalink,
                    4,
                    EVIDENCE,
                    true,
                    () -> assertEquals(
                            List.of("initialize", "notifications/initialized", "tools/call"), script.publicMethods));
        }

        @Override
        protected void verifyBeforePublication() throws IOException {
            assertDurableExclusion(fixture, TaskStatus.running, permalink);
        }
    }

    private static final class InferenceScript extends ScriptedInference {
        private final String permalink;
        private final String pageToken;
        private final List<String> publicMethods = new CopyOnWriteArrayList<>();

        private InferenceScript(final JsonMapper json, final String permalink, final String pageToken) {
            super(json);
            this.permalink = permalink;
            this.pageToken = pageToken;
        }

        @Override
        protected Reply complete(final int round, final String text) {
            assertNoCredentials(text);
            final var body = object(json, text);
            assertTrue(round <= 4, "Unexpected extra inference request (no retries expected)");
            for (final var name : List.of("slack_context", "websearch")) {
                assertTrue(objects(body.get("tools")).stream()
                        .anyMatch(tool -> name.equals(((Map<?, ?>) tool.get("function")).get("name"))));
            }
            final var messages = objects(body.get("messages"));
            assertTrue(text.contains(PRIOR_USER), "Prior raw user mention must reach every followup inference prompt");
            assertTrue(text.contains(PRIOR_BOT), "Prior bot answer must reach every followup inference prompt");
            assertTrue(text.contains(pageToken));
            if (round == 1) {
                assertFalse(text.contains(NAME));
                assertFalse(text.contains(EVIDENCE));
                assertFalse(text.contains(PUBLIC));
                assertFalse(messages.stream().anyMatch(message -> "tool".equals(message.get("role"))));
            } else {
                assertToolResult(messages, "thread-call", EVIDENCE, true);
                if (round >= 3) {
                    assertToolResult(messages, "resolve-call", NAME, true);
                }
                if (round == 4) {
                    assertToolResult(messages, "web-call", PUBLIC, false);
                    assertToolResult(messages, "web-call", permalink, false);
                }
            }
            final var delta =
                    switch (round) {
                        case 1 ->
                            toolCall(
                                    "thread-call",
                                    "slack_context",
                                    Map.of("operation", "thread", "pageToken", pageToken));
                        case 2 ->
                            toolCall(
                                    "resolve-call",
                                    "slack_context",
                                    Map.of("operation", "resolve_user", "userId", "U3"));
                        case 3 -> toolCall("web-call", "websearch", Map.of("query", QUERY, "num_results", 1));
                        default -> Map.<String, Object>of("role", "assistant", "content", FINAL + " " + permalink);
                    };
            return completion(round, delta, round == 4);
        }

        @Override
        protected boolean handlesBlocking(final HttpRequest request) {
            return "public-search.invalid".equals(request.uri().getHost());
        }

        @Override
        protected Reply blockingReply(final HttpRequest request) {
            assertEquals("POST", request.method());
            assertEquals("/mcp", request.uri().getPath());
            assertEquals("exaApiKey=" + "synthetic-exa-key", request.uri().getQuery());
            final var text = requestBody(request);
            assertNoCredentials(text);
            for (final var privateData : List.of(PRIOR_USER, PRIOR_BOT, EVIDENCE, NAME, "<@U3>")) {
                assertFalse(text.contains(privateData), "Public search query must not export private thread data");
            }
            final var body = object(json, text);
            final var method = (String) body.get("method");
            if ("server/discover".equals(method)) {
                // The public search fixture uses the legacy MCP lifecycle.
                return new Reply(
                        "application/json",
                        json.toString(Map.of(
                                "jsonrpc", "2.0",
                                "id", body.get("id"),
                                "error", Map.of("code", -32601, "message", "Method not found"))));
            }
            publicMethods.add(method);
            final Object result =
                    switch (method) {
                        case "initialize" -> Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of());
                        case "notifications/initialized" -> Map.of();
                        case "tools/call" -> {
                            final var params = (Map<?, ?>) body.get("params");
                            assertEquals("web_search_exa", params.get("name"));
                            final var args = (Map<?, ?>) params.get("arguments");
                            assertEquals(QUERY, args.get("query"));
                            assertEquals(1, ((Number) args.get("numResults")).intValue());
                            yield Map.of(
                                    "content",
                                    List.of(Map.of(
                                            "type",
                                            "text",
                                            "text",
                                            "Title: Public release\nURL: " + permalink + "\nText:\n" + PUBLIC)));
                        }
                        default -> throw new AssertionError("Unexpected public MCP method: " + method);
                    };
            return new Reply(
                    "application/json",
                    json.toString(Map.of("jsonrpc", "2.0", "id", body.getOrDefault("id", 0), "result", result)));
        }
    }
}
