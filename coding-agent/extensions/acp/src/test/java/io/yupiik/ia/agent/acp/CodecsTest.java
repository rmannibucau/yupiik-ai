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
package io.yupiik.ia.agent.acp;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ai.acp.protocol.*;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.mapper.DelegatingMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.fusion.mcp.model.Content;
import io.yupiik.fusion.mcp.model.ToolResponse;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.llm.client.codex.model.CodexTokenStore;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class CodecsTest {
    static JsonMapper acpMapper() {
        return mapper(true);
    }

    static JsonMapper mapper() {
        return mapper(false);
    }

    private static JsonMapper mapper(final boolean protocolOnly) {
        final var container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> {
                            final var type = rawType(bean.type());
                            if (JsonCodec.class.isAssignableFrom(type)) {
                                final var model = bean.type() instanceof ParameterizedType parameterized
                                        ? parameterized.getActualTypeArguments()[0].getTypeName()
                                        : type.getName();
                                // Keep protocol-only fixtures independent of core model serialization.
                                return !protocolOnly
                                        || model.startsWith("io.yupiik.ai.acp.")
                                        || model.startsWith("io.yupiik.ai.mcp.")
                                        || model.startsWith("io.yupiik.fusion.mcp.")
                                        || model.startsWith("io.yupiik.ia.agent.acp.");
                            }
                            return JsonMapper.class.isAssignableFrom(type)
                                    || Configuration.class.isAssignableFrom(type)
                                    || EventSender.class.isAssignableFrom(type)
                                    || RuntimeContainer.class.isAssignableFrom(type);
                        };
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
        try {
            final var lookup = container.lookup(JsonMapper.class);
            try {
                return new DelegatingMapper(lookup.instance()) {
                    @Override
                    public void close() {
                        try (container;
                                lookup) {
                            // The lookup owns the mapper; do not also close the borrowed delegate.
                        }
                    }
                };
            } catch (final RuntimeException | Error e) {
                try (lookup) {
                    throw e;
                }
            }
        } catch (final RuntimeException | Error e) {
            try (container) {
                throw e;
            }
        }
    }

    private static Class<?> rawType(final Type type) {
        return (Class<?>) (type instanceof ParameterizedType parameterized ? parameterized.getRawType() : type);
    }

    @Test
    void discoveredCodecsIncludeDurableLoginModelsAndStayFixtureLocal() {
        final var token =
                new CodexTokenStore("fixture-access", "fixture-refresh", "fixture-account", 1234L, "fixture-id");
        try (final var first = mapper();
                final var second = mapper()) {
            assertNotSame(first, second);
            assertEquals(token, first.fromString(CodexTokenStore.class, first.toString(token)));
            try (final var protocol = acpMapper()) {
                assertEquals(
                        new Initialize(1, null, null),
                        protocol.fromString(Initialize.class, "{\"protocolVersion\":1}"));
            }
            assertEquals(token, second.fromString(CodexTokenStore.class, second.toString(token)));
        }
    }

    @Test
    void sharedMcpToolContentUsesGeneratedEnumCodecs() {
        try (final var mapper = mapper()) {
            final var result = mapper.fromString(
                    ToolResponse.class, "{\"content\":[{\"type\":\"text\",\"text\":\"shared\"}],\"isError\":false}");
            assertEquals(Content.Type.text, result.content().getFirst().type());
            assertEquals("shared", result.content().getFirst().text());
        }
    }

    @Test
    void initializeRoundTripsThroughEnvelopeParameters() {
        try (final var mapper = mapper()) {
            final var init = new Initialize(
                    1,
                    Map.of(
                            "fs",
                            Map.of("readTextFile", true),
                            "elicitation",
                            Map.of("form", Map.of()),
                            "session",
                            Map.of("notices", Map.of()),
                            "terminal",
                            false),
                    null);
            final var json = mapper.toString(Envelope.of("2.0", 0, "initialize", init, null, null));
            final var envelope = mapper.fromString(Envelope.class, json);
            final var params = mapper.fromString(Initialize.class, mapper.toString(envelope.params()));
            assertEquals(init, params, json);
        }
    }

    @Test
    void absentOptionalCapabilitiesAndLifecycleParametersDecodeWithoutFabricatingValues() {
        try (final var mapper = mapper()) {
            assertEquals(new Initialize(1, null, null), mapper.fromString(Initialize.class, "{\"protocolVersion\":1}"));
            assertEquals(new ListSessions("/a", null), mapper.fromString(ListSessions.class, "{\"cwd\":\"/a\"}"));
            assertEquals(new ListSessions(null, null), mapper.fromString(ListSessions.class, "{}"));
        }
    }

    @Test
    void typedEnvelopesUnionsAndExactIds() {
        try (final var mapper = mapper()) {
            final var value = mapper.fromString(
                    Envelope.class,
                    "{\"jsonrpc\":\"2.0\",\"id\":9007199254740993,\"method\":\"session/prompt\",\"params\":{\"sessionId\":\"s\",\"prompt\":[{\"type\":\"text\",\"text\":\"hi\"},{\"type\":\"resource_link\",\"uri\":\"file:///tmp/a\",\"name\":\"a\"}]}}");
            assertEquals("9007199254740993", value.id().toString());
            final var prompt = mapper.fromString(Prompt.class, mapper.toString(value.params()));
            assertEquals("resource_link", prompt.prompt().get(1).type());
            assertEquals("file:///tmp/a", prompt.prompt().get(1).uri());
            final var update = Envelope.of(
                    "2.0",
                    null,
                    "session/update",
                    new UpdateParams(
                            "s",
                            new ToolUpdate(
                                    "tool_call_update",
                                    "t",
                                    null,
                                    null,
                                    ToolStatus.completed,
                                    List.of(new ToolContent("content", io.yupiik.ai.acp.protocol.Content.text("ok"))))),
                    null,
                    null);
            final var json = mapper.toString(update);
            assertTrue(json.contains("\"content\":["), json);
            assertFalse(json.contains("\"id\""), json);
            assertFalse(json.contains("\"result\""), json);
            assertEquals(
                    "selected",
                    mapper.fromString(
                                    PermissionResult.class,
                                    "{\"outcome\":{\"outcome\":\"selected\",\"optionId\":\"allow_once\"}}")
                            .outcome()
                            .outcome());
        }
    }
}
