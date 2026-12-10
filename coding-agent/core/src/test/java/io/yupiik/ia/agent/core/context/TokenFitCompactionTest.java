/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import io.yupiik.llm.client.ContextWindowExceededException;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
class TokenFitCompactionTest {
    private static final String PRIOR = "Prior decision: keep ownership explicit and preserve cancellation.";

    private static Map<String, String> settings(final Map<String, String> extra) {
        final var values = new HashMap<String, String>();
        values.put("yca.storageHome", "x");
        values.put("yca.workingDir", ".");
        values.put("yca.provider.providers.length", "1");
        values.put("yca.provider.providers.0.id", "default");
        values.put("yca.provider.providers.0.baseUrl", "https://unused.example/v1/chat/completions");
        values.put("yca.provider.providers.0.model", "m");
        values.put("yca.provider.providers.0.contextWindow", "32000");
        values.put("yca.compaction.tail.budgetTokens", "1");
        values.put("yca.pruning.keepRecent", "2");
        values.putAll(extra);
        return values;
    }

    private static List<Message> history(final String content, final String prior) {
        final var messages = new ArrayList<Message>();
        messages.add(Message.system("Original agent instructions"));
        messages.add(Message.user("<compacted-context>\n" + prior + "\n</compacted-context>"));
        for (var i = 0; i < 60; i++) {
            messages.add(Message.user("event-" + i + ": " + content));
        }
        messages.add(Message.user("Latest request must remain verbatim"));
        return messages;
    }

    private static List<Message> history() {
        return history("x".repeat(600), PRIOR);
    }

    private static CompactionCoordinator coordinator(
            final CodingAgentConfiguration cfg, final JsonMapper mapper, final ChatClient chat) {
        final var providers = new ProviderManager(cfg, mapper);
        return new CompactionCoordinator(
                cfg,
                chat,
                new UsageTracker(providers, chat, null, Clock.systemUTC()),
                providers,
                null,
                "token-fit",
                new BackoffSleeper() {
                    @Override
                    public boolean sleep(final long millis) {
                        return true;
                    }
                },
                cfg.resolveWorkingDir());
    }

    private static String prompt(final ChatCompletionRequest request) {
        return String.valueOf(request.messages().getLast().content());
    }

    private static final class RecordingChat extends ChatClient {
        private final List<ChatCompletionRequest> requests = new ArrayList<>();
        private int sizeFailures;
        private boolean unavailable;
        private AtomicBoolean cancelOnRejection;

        @Override
        public ChatResult chat(
                final ChatCompletionRequest request, final Consumer<PauseEvent> pause, final BooleanSupplier cancelled)
                throws IOException {
            requests.add(request);
            if (sizeFailures-- > 0) {
                if (cancelOnRejection != null) {
                    cancelOnRejection.set(true);
                }
                throw new ContextWindowExceededException();
            }
            if (unavailable) {
                throw new IOException("temporarily unavailable");
            }
            return new ChatResult(
                    Message.assistant("digest: ownership, cancellation, completed events", null), Usage.EMPTY);
        }
    }

    @Nested
    @FusionSupport(modules = AutoModule.class)
    class Auto {
        @Test
        void promptsForContinuityWithoutAPriorDigest(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var messages = history();
            messages.remove(1);
            final var result = coordinator(cfg, mapper, chat).compact(messages, true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            final var request = chat.requests.getFirst();
            final var system = String.valueOf(request.messages().getFirst().content());
            assertTrue(system.contains(
                    "### Active Constraints\n### Current Decisions\n### Observed Progress\n### Open Work"));
            assertTrue(system.contains("distinguish historical results from current verification"));
            assertTrue(prompt(request).startsWith("Create a new summary"));
            assertFalse(prompt(request).contains("<prior-summary>"));
        }

        @Test
        void combinesTheSamePrefixAndPreservesPriorFocusToolsAndTail(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var messages = history();
            final var call = new ToolCall(
                    "read-1", "function", new ToolCall.FunctionCall("read", "{\"path\":\"src/A.java\"}"), 0);
            messages.add(20, Message.assistant("inspect file", List.of(call)));
            messages.add(
                    21, new Message("tool", "error: missing file", null, null, call.id(), Map.of("is_error", true)));
            final var original = List.copyOf(messages);
            final var chat = new RecordingChat();
            final var coordinator = coordinator(cfg, mapper, chat);
            final var cutoff = coordinator.eligibleCutoff(messages);
            final var chunks = coordinator.chunkCompact(messages.subList(2, cutoff), coordinator.effectiveChunkCap());
            assertTrue(chunks.size() > 1, "the existing character policy needs multiple calls");

            final var result = coordinator.compact(messages, true, "Focus on outstanding checks", 2);

            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(1, chat.requests.size());
            final var request = chat.requests.getFirst();
            final var text = prompt(request);
            assertTrue(text.contains("<prior-summary>\n" + PRIOR + "\n</prior-summary>"));
            assertTrue(text.contains("Use the required format even if the previous summary has older headings"));
            assertTrue(text.contains(String.join("", chunks)), "no rendered source event is removed or reordered");
            assertTrue(text.contains("Focus on outstanding checks"));
            assertTrue(text.contains("[Tool result FAILED]: error: missing file"));
            assertTrue(text.contains("read({\"path\":\"src/A.java\"})"));
            assertEquals(original, messages, "the source history is immutable");
            assertEquals(
                    original.subList(cutoff, original.size()),
                    result.messages().subList(2, result.messages().size()));
            final var input = request.messages().stream()
                            .mapToLong(m -> TokenEstimator.estimate(String.valueOf(m.content())))
                            .sum()
                    + 64;
            assertTrue(input + request.maxTokens() <= 24000 * 80L / 100L);
        }

        @Test
        void adaptivePackingReplacesFourCharacterChunksWithTwoRequests(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var coordinator = coordinator(cfg, mapper, chat);
            final var messages = history("x".repeat(1200), PRIOR);
            final var call = new ToolCall("adaptive-read", "function", new ToolCall.FunctionCall("read", "{}"), 0);
            messages.add(35, Message.assistant("ADAPTIVE CALL", List.of(call)));
            messages.add(36, Message.tool(call.id(), "ADAPTIVE RESULT"));
            final var cutoff = coordinator.eligibleCutoff(messages);
            final var legacy = coordinator.chunkCompact(messages.subList(2, cutoff), coordinator.effectiveChunkCap());
            assertEquals(4, legacy.size());
            assertEquals(
                    CompactionResult.Mode.SUMMARY,
                    coordinator.compact(messages, true, null, 2).mode());
            assertEquals(2, chat.requests.size());
            final var first = prompt(chat.requests.getFirst());
            final var second = prompt(chat.requests.getLast());
            assertTrue(first.contains("(More conversation follows.)"));
            assertTrue(second.contains("<summary>digest:"));
            assertTrue(first.contains("ADAPTIVE CALL") || second.contains("ADAPTIVE CALL"));
            assertEquals(first.contains("ADAPTIVE CALL"), first.contains("ADAPTIVE RESULT"));
            assertEquals(second.contains("ADAPTIVE CALL"), second.contains("ADAPTIVE RESULT"));
            final var source = first.substring(
                            first.indexOf("Conversation:\n") + "Conversation:\n".length(),
                            first.lastIndexOf("\n(More conversation follows.)"))
                    + second.substring(second.indexOf("</summary>") + "</summary>".length());
            assertEquals(String.join("", legacy), source);
        }

        @Test
        void denseContentStaysChunked(final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var coordinator = coordinator(cfg, mapper, chat);
            final var messages = history("[]".repeat(300), PRIOR);
            final var result = coordinator.compact(messages, true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(2, chat.requests.size(), "equal character counts can have very different token costs");
        }

        @Test
        void priorDigestCountsTowardTheBudget(final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var result =
                    coordinator(cfg, mapper, chat).compact(history("x".repeat(600), "p".repeat(16000)), true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(2, chat.requests.size());
        }

        @Test
        void focusCountsTowardTheBudget(final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var result = coordinator(cfg, mapper, chat).compact(history(), true, "f".repeat(16000), 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(2, chat.requests.size());
        }

        @Test
        void sizeRejectionFallsBackToTheOriginalChunks(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            chat.sizeFailures = 1;
            final var result = coordinator(cfg, mapper, chat).compact(history(), true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(3, chat.requests.size(), "one combined rejection followed by two original chunks");
            assertTrue(prompt(chat.requests.get(1)).length()
                    < prompt(chat.requests.getFirst()).length());
            assertTrue(prompt(chat.requests.getLast()).contains("<summary>digest:"));
            assertTrue(prompt(chat.requests.getLast()).contains("return one replacement handoff"));
            assertEquals(
                    chat.requests.getFirst().messages().getFirst().content(),
                    chat.requests.getLast().messages().getFirst().content());
        }

        @Test
        void chunkRejectionStillHalvesWithoutRepeatingTheCombinedRequest(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            chat.sizeFailures = 2;
            final var coordinator = coordinator(cfg, mapper, chat);
            final var messages = history();
            final var halfSizeChunks = coordinator.chunkCompact(
                    messages.subList(2, coordinator.eligibleCutoff(messages)), coordinator.effectiveChunkCap() / 2);
            final var result = coordinator.compact(messages, true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(
                    2 + halfSizeChunks.size(),
                    chat.requests.size(),
                    "combined rejection, original rejection, then half-size chunks");
            assertTrue(prompt(chat.requests.get(2)).length()
                    < prompt(chat.requests.get(1)).length());
            assertTrue(chat.requests.stream()
                    .skip(1)
                    .allMatch(r -> prompt(r).length()
                            < prompt(chat.requests.getFirst()).length()));
        }

        @Test
        void transientFailureKeepsRawHistoryWithoutTryingTheChunks(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            chat.unavailable = true;
            final var messages = history();
            final var result = coordinator(cfg, mapper, chat).compact(messages, true, null, 2);
            assertEquals(CompactionResult.Mode.NONE, result.mode());
            assertEquals(messages, result.messages());
            assertEquals(2, chat.requests.size(), "only the configured transient retry budget is used");
            assertEquals(prompt(chat.requests.getFirst()), prompt(chat.requests.getLast()));
        }

        @Test
        void cancellationDoesNotStartTheFallback(final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var cancelled = new AtomicBoolean();
            final var chat = new RecordingChat();
            chat.sizeFailures = 1;
            chat.cancelOnRejection = cancelled;
            final var messages = history();
            final var result =
                    coordinator(cfg, mapper, chat).compact(messages, true, null, 2, cancelled::get, ChatSettings.EMPTY);
            assertEquals(CompactionResult.Mode.NONE, result.mode());
            assertEquals(messages, result.messages());
            assertEquals(1, chat.requests.size());
        }

        @Test
        void speculativeSummaryUsesTheCapturedBudgetAndSameFallback(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            chat.sizeFailures = 1;
            final var coordinator = coordinator(cfg, mapper, chat);
            final var source = coordinator
                    .prepareSpeculation(history(), ChatSettings.EMPTY, 0)
                    .orElseThrow();
            final var candidate = coordinator.generateSpeculativeSummary(source, () -> false);
            assertNotNull(candidate);
            assertEquals(3, chat.requests.size());
            assertEquals(2, candidate.summarizerCalls(), "successful responses retain existing accounting semantics");
            assertFalse(candidate.summary().isBlank());
            assertTrue(String.valueOf(
                            chat.requests.getFirst().messages().getFirst().content())
                    .contains("## Continuity Handoff"));
            assertTrue(prompt(chat.requests.getLast()).contains("return one replacement handoff"));
        }

        @Test
        void speculativeSummaryCombinesTheSameRenderedPrefix(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var coordinator = coordinator(cfg, mapper, chat);
            final var source = coordinator
                    .prepareSpeculation(history(), ChatSettings.EMPTY, 0)
                    .orElseThrow();
            final var chunks = coordinator.chunkCompact(source.prefix().subList(2, source.cutoff()), source.chunkCap());
            assertTrue(chunks.size() > 1);
            final var candidate = coordinator.generateSpeculativeSummary(source, () -> false);
            assertNotNull(candidate);
            assertEquals(1, chat.requests.size());
            assertEquals(1, candidate.summarizerCalls());
            assertTrue(prompt(chat.requests.getFirst()).contains(String.join("", chunks)));
        }
    }

    public static class AutoModule extends ConfigurationTestModule {
        public AutoModule() {
            // Keep the 32k-window batching fixture's output reserve independent of the product default.
            super(settings(Map.of("yca.model.compact.max_tokens", "8192")));
        }
    }

    @Nested
    @FusionSupport(modules = ExplicitCapModule.class)
    class ExplicitCap {
        @Test
        void neverEnlargesTheConfiguredCharacterCap(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var coordinator = coordinator(cfg, mapper, chat);
            final var messages = history();
            final var cutoff = coordinator.eligibleCutoff(messages);
            final var chunks = coordinator.chunkCompact(messages.subList(2, cutoff), 10000);
            final var result = coordinator.compact(messages, true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(chunks.size(), chat.requests.size());
            assertTrue(chat.requests.size() > 1);
        }
    }

    public static class ExplicitCapModule extends ConfigurationTestModule {
        public ExplicitCapModule() {
            super(settings(Map.of("yca.compaction.summarizer.chunkChars", "10000")));
        }
    }

    @Nested
    @FusionSupport(modules = OutputBudgetModule.class)
    class OutputBudget {
        @Test
        void reservesTheConfiguredCompletionBudget(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var result = coordinator(cfg, mapper, chat).compact(history(), true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertEquals(2, chat.requests.size());
            assertTrue(
                    chat.requests.stream().allMatch(r -> Integer.valueOf(12000).equals(r.maxTokens())));
        }
    }

    public static class OutputBudgetModule extends ConfigurationTestModule {
        public OutputBudgetModule() {
            super(settings(Map.of("yca.model.compact.max_tokens", "12000")));
        }
    }

    @Nested
    @FusionSupport(modules = SmallCompactModelModule.class)
    class SmallCompactModel {
        @Test
        void usesTheCompactModelWindowRatherThanTheConversationWindow(
                final JsonMapper mapper, @Fusion final CodingAgentConfiguration cfg) {
            final var chat = new RecordingChat();
            final var result = coordinator(cfg, mapper, chat).compact(history(), true, null, 2);
            assertEquals(CompactionResult.Mode.SUMMARY, result.mode());
            assertTrue(chat.requests.size() > 1);
            assertTrue(chat.requests.stream().allMatch(r -> "$compact/mini".equals(r.model())));
        }
    }

    public static class SmallCompactModelModule extends ConfigurationTestModule {
        public SmallCompactModelModule() {
            super(settings(Map.of(
                    "yca.provider.providers.length", "2",
                    "yca.provider.providers.0.contextWindow", "128000",
                    "yca.provider.providers.0.backgroundModelOverrides.compact.name", "$compact/mini",
                    "yca.provider.providers.1.id", "compact",
                    "yca.provider.providers.1.baseUrl", "https://unused.example/v1/chat/completions",
                    "yca.provider.providers.1.model", "mini",
                    "yca.provider.providers.1.contextWindow", "16000")));
        }
    }
}
