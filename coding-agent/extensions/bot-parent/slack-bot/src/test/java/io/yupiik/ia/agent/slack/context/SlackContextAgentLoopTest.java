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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Assembled admission/worker/mailbox/core loop acceptance. Only Slack and inference HTTP and the
 * container boundary are faked. The sandbox runs real ChatClient, AgentLoop, tool dispatch and file
 * sessions; it translates the container mount path and writes the loop's answer to the worker result.
 * The mount fixture tests wiring, not real tmpfs or Docker isolation (covered separately).
 */
@FusionSupport(modules = SlackContextAgentLoopTest.AgentModule.class)
class SlackContextAgentLoopTest {
    @Fusion
    private SlackPrompts baselinePrompts;

    private static final String TOKEN = "agent-loop-action-secret";
    private static final String NAME = "CanaryMemberAgentLoop";
    private static final String QUERY = "canary query agent loop";
    private static final String EVIDENCE = "Canary evidence retrieved only through Slack context";
    private static final String FINAL = "Canary final answer: " + NAME + ": " + EVIDENCE;

    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inferenceChoosesContextAndReceivesRealToolResultsBeforeWorkerPublication(final boolean ambiguous)
            throws Exception {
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
                new SlackThreadConfiguration(false, List.of(), 20, 100, 65536, 3, 24),
                false);
        try (final var fixture = new SlackDomainFixture(root, 4, 2);
                final var actions = new SlackActionRegistry(config, Clock.systemUTC());
                final var dispatcher = new SlackContextAttempt.Dispatcher(config);
                final var sandbox = new CoreSandbox(fixture)) {
            final var admission = new SlackAdmission(
                    fixture.configuration, new SlackMentionParser(), fixture.store, actions, Clock.systemUTC());
            final var payload = fixture.payload(Map.of(
                    "type", "event_callback",
                    "event_id", "EvCoreContext",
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
                                    Instant.now().getEpochSecond() + ".000100",
                                    "thread_ts",
                                    "1.1",
                                    "text",
                                    "<@UBOT> Find the release evidence from <@U1>.",
                                    "action_token",
                                    TOKEN)));
            final var id = admission.admit(payload).orElseThrow();
            assertEquals(TaskStatus.queued, fixture.store.list().getFirst().status());
            final var timestamp = (Instant.now().getEpochSecond() - 10) + ".000001";
            final var permalink = "https://example.slack.com/archives/C1/p" + timestamp.replace(".", "");
            sandbox.permalink = permalink;
            fixture.response = exchange -> switch (exchange.request().uri().getPath()) {
                case "/api/users.info" -> {
                    assertEquals("user=U1", exchange.body());
                    yield fixture.json.toString(Map.of(
                            "ok",
                            true,
                            "user",
                            Map.of(
                                    "id",
                                    "U1",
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
                case "/api/assistant.search.context" -> {
                    final var body = object(fixture.json, exchange.body());
                    assertEquals(TOKEN, body.get("action_token"));
                    assertEquals("in:<#C1> from:<@U1> \"" + QUERY + "\"", body.get("query"));
                    assertEquals("C1", body.get("context_channel_id"));
                    assertEquals(List.of("public_channel"), body.get("channel_types"));
                    yield fixture.json.toString(Map.of(
                            "ok",
                            true,
                            "results",
                            Map.of(
                                    "messages",
                                    List.of(Map.of(
                                            "author_user_id",
                                            "U1",
                                            "team_id",
                                            "T1",
                                            "channel_id",
                                            "C1",
                                            "message_ts",
                                            timestamp,
                                            "content",
                                            EVIDENCE,
                                            "permalink",
                                            permalink)))));
                }
                case "/api/chat.postMessage" -> {
                    assertTrue(sandbox.stopped(), "Runtime stop must be confirmed before publication");
                    assertEquals(3, sandbox.rounds(), "Two real tool rounds precede the final answer");
                    assertTrue(Files.isDirectory(sandbox.directory()), "Attempt lives through publication");
                    assertDurableExclusion(fixture, TaskStatus.publishing, permalink);
                    final var body = object(fixture.json, exchange.body());
                    assertEquals("C1", body.get("channel"));
                    assertEquals("1.1", body.get("thread_ts"));
                    final var section = (Map<?, ?>) ((List<?>) body.get("blocks")).getFirst();
                    assertEquals(Map.of("type", "plain_text", "text", FINAL + " " + permalink), section.get("text"));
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
            sandbox.completed().get(5, TimeUnit.SECONDS);
            assertDurableExclusion(fixture, ambiguous ? TaskStatus.recovery_blocked : TaskStatus.done, permalink);
            final var saved =
                    new SlackStore(fixture.configuration, fixture.json).list().getFirst();
            assertEquals(id, saved.id());
            assertEquals(ambiguous ? null : "2.1", saved.messageTs());
            assertEquals(saved.runtimeId() + "-answer", saved.publicationId());
            assertEquals(
                    List.of("/api/users.info", "/api/assistant.search.context", "/api/chat.postMessage"),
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
            assertEquals(3, fixture.exchanges.size());
            assertEquals(3, sandbox.rounds());
            final var nextPrompt = new SlackPromptRenderer(SlackDomainFixture.prompts(baselinePrompts), fixture.json)
                    .render(
                            SlackDomainFixture.task("next", "U1", TaskStatus.queued, System.currentTimeMillis()),
                            fixture.store.list(),
                            false,
                            Map.of());
            assertExcluded(nextPrompt, permalink);
        }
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
        for (final var canary : List.of(NAME, QUERY, EVIDENCE, FINAL, permalink)) {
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
                    Map.entry("yca.llm.maxIterations", "4"),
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
            super(fixture, baselineAgent, SlackContextAgentLoopTest::assertNoCredentials);
            this.fixture = fixture;
        }

        @Override
        protected Scenario scenario(
                final String prompt, final AgentConfigurationDocument document, final JsonMapper json) {
            assertExcluded(prompt, permalink);
            return new Scenario(
                    new InferenceScript(json, permalink), FINAL + " " + permalink, 3, EVIDENCE, false, () -> {});
        }

        @Override
        protected void verifyBeforePublication() throws IOException {
            assertDurableExclusion(fixture, TaskStatus.running, permalink);
        }
    }

    private static final class InferenceScript extends ScriptedInference {
        private final String permalink;

        private InferenceScript(final JsonMapper json, final String permalink) {
            super(json);
            this.permalink = permalink;
        }

        @Override
        protected Reply complete(final int round, final String text) {
            assertNoCredentials(text);
            final var body = object(json, text);
            assertTrue(round <= 3, "Unexpected extra inference request (no retries expected)");
            assertTrue(objects(body.get("tools")).stream()
                    .anyMatch(tool -> "slack_context".equals(((Map<?, ?>) tool.get("function")).get("name"))));
            final var messages = objects(body.get("messages"));
            if (round == 1) {
                assertExcluded(text, permalink);
                assertFalse(messages.stream().anyMatch(message -> "tool".equals(message.get("role"))));
            } else {
                assertToolResult(messages, "resolve-call", NAME, true);
                if (round == 3) {
                    assertToolResult(messages, "search-call", EVIDENCE, true);
                    assertToolResult(messages, "search-call", permalink, true);
                }
            }
            final var delta =
                    switch (round) {
                        case 1 ->
                            toolCall(
                                    "resolve-call",
                                    "slack_context",
                                    Map.of("operation", "resolve_user", "userId", "U1"));
                        case 2 ->
                            toolCall(
                                    "search-call",
                                    "slack_context",
                                    Map.of("operation", "search", "authorUserId", "U1", "terms", List.of(QUERY)));
                        default -> Map.<String, Object>of("role", "assistant", "content", FINAL + " " + permalink);
                    };
            return completion(round, delta, round == 3);
        }
    }
}
