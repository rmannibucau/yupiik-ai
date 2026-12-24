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
package io.yupiik.ia.agent.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

@FusionSupport(modules = ModelRoundObservationTest.Module.class)
class ModelRoundObservationTest {
    @Test
    void internalStreamRetriesRemainOneCorrelatedMainRequest(@Fusion final CodingAgentConfiguration configuration) {
        final var events = new ArrayList<Object>();
        final var calls = new AtomicInteger();
        try (final var client = new ChatClient() {
            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled)
                    throws IOException {
                if (calls.incrementAndGet() == 1) {
                    throw new IOException("private transport failure");
                }
                return Message.assistant("private reply", null);
            }
        }) {
            final var processor = new ModelRoundProcessor(client, configuration, new PrecisionDurationMarkerProvider());
            final var observer = (ModelRoundProcessor.Observer) Proxy.newProxyInstance(
                    ModelRoundProcessor.Observer.class.getClassLoader(),
                    new Class<?>[] {ModelRoundProcessor.Observer.class},
                    (proxy, method, arguments) -> null);
            TurnObservation.run(new EventSender(events::add), "session", "child", true, turnOwner -> {
                try {
                    processor.stream(
                            new ChatCompletionRequest("m", List.of(), null, null, null, null, null, null, null, null)
                                    .withSessionId("session")
                                    .withContext(new ChatCompletionRequest.Context(turnOwner.correlation(), null)),
                            new Usage[] {Usage.EMPTY},
                            () -> false,
                            pause -> {},
                            delta -> {},
                            observer);
                    return null;
                } catch (final IOException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        assertEquals(2, calls.get());
        final var requests = events.stream()
                .filter(ProviderRequestObservation.class::isInstance)
                .map(ProviderRequestObservation.class::cast)
                .toList();
        assertEquals(2, requests.size());
        assertEquals(requests.getFirst().requestId(), requests.getLast().requestId());
        assertEquals(
                ((TurnObservation) events.getFirst()).turnId(),
                requests.getLast().turnId());
        assertEquals("child", requests.getLast().subagentId());
        assertEquals(ProviderRequestObservation.Kind.MAIN, requests.getLast().kind());
        assertEquals(
                ProviderRequestObservation.Outcome.SUCCESS, requests.getLast().outcome());
        assertEquals(1, requests.getLast().waits());
        assertEquals(0, requests.getLast().requestedWaitMillis());
        assertNull(requests.getLast().usage());
    }

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of("yca.llm.streamRetriesMaxAttempts", "1", "yca.llm.retriesBaseDelayMs", "0"));
        }
    }
}
