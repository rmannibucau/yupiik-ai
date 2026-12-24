/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.ContextManager;
import io.yupiik.ia.agent.core.context.UsageTracker;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.events.UserPromptSubmitEvent;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.StatusReporter;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(TestJsonMapper.class)
class SessionTitleWiringTest {
    @TempDir
    private Path root;

    @ParameterizedTest
    @ValueSource(strings = {"null", "empty", "system"})
    void onlyFirstAcceptedParentPromptGeneratesTitle(final String historyKind, final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new Fixture(mapper, null, false)) {
            if ("system".equals(historyKind)) {
                fixture.store.append(fixture.id, SessionEntry.of(1, "system", "workspace marker", null, null));
            }
            final var history = "null".equals(historyKind) ? null : fixture.store.load(fixture.id);
            final var prompt = "\n  Repair session title wiring\nPRIVATE SECOND LINE";
            assertEquals("done", fixture.loop.run(prompt, null, fixture.id, history, () -> false));
            fixture.drain();

            assertEquals(1, fixture.chats.size());
            assertEquals(1, fixture.streams.size());
            final var request = fixture.chats.getFirst();
            assertEquals("$titles/tiny", request.model());
            assertEquals(false, request.stream());
            assertEquals(fixture.id, request.sessionId());
            assertEquals(2, request.messages().size());
            assertEquals("system", request.messages().getFirst().role());
            assertEquals(
                    Message.user("Repair session title wiring"),
                    request.messages().getLast());
            assertNull(request.tools());
            assertNull(request.toolChoice());
            assertEquals(96, request.maxTokens());
            assertEquals(0.2, request.temperature());
            assertTrue(
                    fixture.historyAtChat.getFirst().stream()
                            .anyMatch(m -> "user".equals(m.role()) && prompt.equals(m.content())),
                    "the accepted prompt must be stored before title generation");
            assertTrue(fixture.streams.getFirst().messages().stream()
                    .anyMatch(m -> "user".equals(m.role()) && prompt.equals(m.content())));
            assertFalse("$titles/tiny".equals(fixture.streams.getFirst().model()));
            assertEquals("Repair session title wiring", fixture.store.title(fixture.id));
            assertEquals(
                    List.of(new AgentEvent.TitleChanged("Repair session title wiring", fixture.id, root)),
                    fixture.events.stream()
                            .filter(AgentEvent.TitleChanged.class::isInstance)
                            .toList());

            fixture.store.list();
            assertEquals("done", fixture.loop.resume(null, fixture.id, fixture.store.load(fixture.id), () -> false));
            assertEquals(
                    "done",
                    fixture.loop.run(
                            "A second real prompt", null, fixture.id, fixture.store.load(fixture.id), () -> false));
            fixture.drain();
            assertEquals(1, fixture.chats.size());
            assertEquals(3, fixture.streams.size());
        }
    }

    @Test
    void listingAndResumingUntitledSessionNeverGenerateTitle(final JsonMapper mapper) throws Exception {
        try (final var fixture = new Fixture(mapper, null, false)) {
            fixture.store.append(fixture.id, SessionEntry.of(1, "user", "Original task", null, null));
            assertEquals(1, fixture.store.list().size());
            fixture.drain();
            assertTrue(fixture.chats.isEmpty());
            assertTrue(fixture.streams.isEmpty());

            assertEquals("done", fixture.loop.resume(null, fixture.id, fixture.store.load(fixture.id), () -> false));
            fixture.drain();
            assertTrue(fixture.chats.isEmpty());
            assertEquals(1, fixture.streams.size());
            assertEquals("", fixture.store.title(fixture.id));
            assertTrue(fixture.events.stream().noneMatch(AgentEvent.TitleChanged.class::isInstance));
        }
    }

    @Test
    void secondPromptOnUntitledHistoryDoesNotAttemptGeneration(final JsonMapper mapper) throws Exception {
        // A fresh loop/generator and no saved title ensure neither one-shot nor title dedup hides a bad history guard.
        try (final var fixture = new Fixture(mapper, null, false)) {
            fixture.store.append(fixture.id, SessionEntry.of(1, "user", "Original task", null, null));
            fixture.store.append(fixture.id, SessionEntry.of(2, "assistant", "Original answer", null, null));
            assertEquals(
                    "done",
                    fixture.loop.run("Second task", null, fixture.id, fixture.store.load(fixture.id), () -> false));
            fixture.drain();
            assertTrue(fixture.chats.isEmpty());
            assertEquals(1, fixture.streams.size());
            assertEquals("", fixture.store.title(fixture.id));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void subagentNeverGeneratesTitleEvenWithInitialHistory(final boolean systemHistory, final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new Fixture(mapper, "child-1", false)) {
            if (systemHistory) {
                fixture.store.append(fixture.id, SessionEntry.of(1, "system", "workspace marker", null, null));
            }
            assertEquals(
                    "done",
                    fixture.loop.run("Child task", null, fixture.id, fixture.store.load(fixture.id), () -> false));
            fixture.drain();
            assertTrue(fixture.chats.isEmpty());
            assertEquals(1, fixture.streams.size());
            assertEquals("", fixture.store.title(fixture.id));
            assertTrue(fixture.events.stream().noneMatch(AgentEvent.TitleChanged.class::isInstance));
        }
    }

    @Test
    void rejectedInitialPromptNeverGeneratesTitle(final JsonMapper mapper) throws Exception {
        try (final var fixture = new Fixture(mapper, null, true)) {
            fixture.loop.run("Rejected task", null, fixture.id, List.of(), () -> false);
            fixture.drain();
            assertTrue(fixture.chats.isEmpty());
            assertTrue(fixture.store.load(fixture.id).stream()
                    .noneMatch(m -> "user".equals(m.role()) && "Rejected task".equals(m.content())));
            assertEquals("", fixture.store.title(fixture.id));
        }
    }

    private final class Fixture implements AutoCloseable {
        private final InMemorySessionStore store = new InMemorySessionStore(Clock.systemUTC());
        private final String id = store.create();
        private final List<ChatCompletionRequest> chats = new CopyOnWriteArrayList<>();
        private final List<ChatCompletionRequest> streams = new CopyOnWriteArrayList<>();
        private final List<List<Message>> historyAtChat = new CopyOnWriteArrayList<>();
        private final List<AgentEvent> events = new CopyOnWriteArrayList<>();
        private final ExecutorService executor;
        private final AgentLoop loop;

        private Fixture(final JsonMapper mapper, final String subagentId, final boolean rejectPrompt) {
            final var configuration = mapper.fromString(CodingAgentConfiguration.class, """
                    {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                     "llm":{"maxIterations":2},"compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},
                     "pruning":{"enabled":false},"compression":{},"optimize":{},"todos":{},"tools":{},
                     "memory":{"enabled":false},"skills":{"enabled":false},"httpClient":{},
                     "provider":{"providers":[
                       {"id":"main","model":"main-model","contextWindow":32000,"outputTokens":1024,
                        "backgroundModelOverrides":{"title":{"name":"$titles/tiny","temperature":0.2,"max_tokens":96}}},
                       {"id":"titles","model":"tiny","contextWindow":32000,"outputTokens":1024}]}}
                    """.formatted(root, root));
            final var providers = new ProviderManager(configuration, mapper);
            final var client = new ChatClient() {
                @Override
                public ChatResult chat(final ChatCompletionRequest request, final BooleanSupplier cancelled) {
                    chats.add(request);
                    historyAtChat.add(store.load(id));
                    return new ChatResult(Message.assistant("Repair session title wiring", null), null);
                }

                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    streams.add(request);
                    return Message.assistant("done", null);
                }
            };
            final var emitter = new EventSender(new Emitter() {
                @Override
                public <T> void emit(final T event) {
                    if (rejectPrompt && event instanceof UserPromptSubmitEvent submit) {
                        submit.result().forbid("Test rejection");
                    }
                    if (event instanceof AgentEvent agentEvent) {
                        events.add(agentEvent);
                    }
                }
            });
            final var usage = new UsageTracker(providers, null, null, Clock.systemUTC());
            executor = Executors.newSingleThreadExecutor();
            loop = new AgentLoop(
                    new SubagentDeliveryBus(),
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    new PermissionService(configuration, root),
                    usage,
                    null,
                    new ContextManager(configuration, usage, null),
                    null,
                    store,
                    new SystemPromptBuilder(root) {
                        @Override
                        public String build(final String prompt, final AgentConfiguration agent) {
                            return "system prompt";
                        }
                    },
                    null,
                    new StatusReporter(),
                    emitter,
                    mapper,
                    null,
                    providers,
                    null,
                    Clock.systemUTC(),
                    null,
                    null,
                    executor,
                    subagentId,
                    subagentId == null ? null : "child",
                    null,
                    root,
                    new DisabledSandbox(root));
        }

        private void drain() throws Exception {
            // Generation is queued synchronously by run; FIFO completion makes zero-call assertions deterministic too.
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            try {
                loop.close();
            } finally {
                executor.close();
            }
        }
    }
}
