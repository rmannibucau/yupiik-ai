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
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.NativeProviderConfiguration;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = ChatClientRejectedToolOutputsTest.ResponsesModule.class)
class ChatClientRejectedToolOutputsTest {
    @TempDir
    static Path storageHome;

    @Test
    void validHistoryRetainsRequestIdentity(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var request = request(List.of(assistant("valid"), Message.tool("valid", "ok")), Map.of());
        try (final var http = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null));
                final var client = new ChatClient(
                        configuration, mapper, new ProviderManager(configuration, mapper), Clock.systemUTC(), http)) {
            assertSame(request, client.repairRejectedToolOutputs(request));
        }
    }

    @Test
    void orphanOnlyIsRemovedFromOutgoingCopy(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var history = new ArrayList<>(List.of(Message.tool("orphan", "lost")));
        final var request = request(history, Map.of());
        try (final var http = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null));
                final var client = new ChatClient(
                        configuration, mapper, new ProviderManager(configuration, mapper), Clock.systemUTC(), http)) {
            assertTrue(client.repairRejectedToolOutputs(request).messages().isEmpty());
            assertSame(history, request.messages());
            assertEquals(1, history.size());
        }
    }

    @Test
    void mixedHistoryPreservesPairsReasoningAndRequestMetadata(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var assistant = assistant("valid");
        final var result = Message.tool("valid", "ok");
        final var history =
                new ArrayList<>(List.of(Message.user("hi"), assistant, result, Message.tool("orphan", "lost")));
        final var extras = Map.<String, Object>of("metadata", Map.of("key", "value"), "custom_option", true);
        final var request = request(history, extras);
        try (final var http = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null));
                final var client = new ChatClient(
                        configuration, mapper, new ProviderManager(configuration, mapper), Clock.systemUTC(), http)) {
            final var repaired = client.repairRejectedToolOutputs(request);
            assertEquals(List.of(history.getFirst(), assistant, result), repaired.messages());
            assertSame(assistant, repaired.messages().get(1));
            assertSame(result, repaired.messages().get(2));
            assertSame(assistant.others(), repaired.messages().get(1).others());
            assertSame(request.others(), repaired.others());
            assertSame(request.settings(), repaired.settings());
            assertSame(request.tools(), repaired.tools());
            assertEquals(request.model(), repaired.model());
            assertEquals(request.temperature(), repaired.temperature());
            assertEquals(request.topP(), repaired.topP());
            assertEquals(request.stream(), repaired.stream());
            assertEquals(request.toolChoice(), repaired.toolChoice());
            assertEquals(request.maxTokens(), repaired.maxTokens());
            assertEquals(request.reasoningEffort(), repaired.reasoningEffort());
            assertEquals(request.sessionId(), repaired.sessionId());
            assertEquals(4, history.size());
            assertSame(history, request.messages());
            assertSame(extras, request.others());
            assertSame(repaired, client.repairRejectedToolOutputs(repaired));
        }
    }

    @Test
    void callSkippedBySerializationDoesNotProtectItsOutput(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var assistant = Message.assistant("still useful", List.of(new ToolCall("skipped", "function", null, 0)));
        final var request = request(List.of(assistant, Message.tool("skipped", "ok")), Map.of());
        try (final var http = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null));
                final var client = new ChatClient(
                        configuration, mapper, new ProviderManager(configuration, mapper), Clock.systemUTC(), http)) {
            assertEquals(
                    List.of(assistant),
                    client.repairRejectedToolOutputs(request).messages());
            assertEquals(2, request.messages().size());
        }
    }

    @Test
    void statefulContinuationsAndOverriddenInputAreUntouched(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        try (final var http = new HttpClientProducer()
                        .httpClient(configuration, new NativeProviderConfiguration(null, null));
                final var client = new ChatClient(
                        configuration, mapper, new ProviderManager(configuration, mapper), Clock.systemUTC(), http)) {
            for (final var extras : List.of(
                    Map.<String, Object>of("previous_response_id", "resp_previous"),
                    Map.<String, Object>of("conversation", "conv_previous"),
                    Map.<String, Object>of("conversation", Map.of("id", "conv_previous")),
                    Map.<String, Object>of(
                            "input",
                            List.of(Map.of(
                                    "type", "function_call_output", "call_id", "orphan", "output", "override"))))) {
                final var request = request(List.of(Message.tool("orphan", "ok")), extras);
                assertSame(request, client.repairRejectedToolOutputs(request));
            }
        }
    }

    private static ChatCompletionRequest request(final List<Message> history, final Map<String, Object> extras) {
        return new ChatCompletionRequest(
                "$repair/test-model",
                history,
                0.3,
                0.8,
                false,
                List.of(),
                "auto",
                123,
                "high",
                extras,
                "session-to-preserve",
                ChatSettings.EMPTY);
    }

    private static Message assistant(final String id) {
        return new Message(
                "assistant",
                "reading",
                null,
                List.of(new ToolCall(id, "function", new ToolCall.FunctionCall("read", "{}"), 0)),
                null,
                Map.of(
                        "reasoningItems",
                        List.of(Map.of(
                                "type",
                                "reasoning",
                                "id",
                                "rs_1",
                                "summary",
                                List.of(),
                                "encrypted_content",
                                "opaque")),
                        "custom_message_metadata",
                        "keep"));
    }

    public static class ResponsesModule extends ConfigurationTestModule {
        public ResponsesModule() {
            super(Map.of(
                    "yca.storageHome", storageHome.toString(),
                    "yca.provider.providers.length", "1",
                    "yca.provider.providers.0.id", "repair",
                    "yca.provider.providers.0.model", "test-model",
                    "yca.provider.providers.0.api", "responses",
                    "yca.provider.providers.0.apiKey", "test-key",
                    "yca.provider.providers.0.baseUrl", "http://127.0.0.1:1/v1"));
        }
    }
}
