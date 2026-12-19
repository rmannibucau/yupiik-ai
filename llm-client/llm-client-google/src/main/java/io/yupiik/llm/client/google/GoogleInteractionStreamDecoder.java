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
package io.yupiik.llm.client.google;

import static io.yupiik.llm.client.google.GoogleInteractionDialect.STEPS_KEY;
import static io.yupiik.llm.client.google.GoogleInteractionDialect.epochSeconds;
import static io.yupiik.llm.client.google.GoogleInteractionDialect.errorMessage;
import static io.yupiik.llm.client.google.GoogleInteractionDialect.finishReason;
import static io.yupiik.llm.client.google.GoogleInteractionDialect.steps;
import static io.yupiik.llm.client.google.GoogleInteractionDialect.usage;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.spi.SseParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Projects the v1 deltas and reassembles provider steps, with state local to one stream. */
final class GoogleInteractionStreamDecoder {
    private final JsonMapper mapper;
    private final Map<Integer, Step> open = new TreeMap<>();
    private final Map<Integer, Map<String, Object>> completed = new TreeMap<>();
    private Usage latestUsage;
    private boolean started;
    private boolean ended;
    private boolean hasCalls;
    private String stepError;

    GoogleInteractionStreamDecoder(final JsonMapper mapper) {
        this.mapper = mapper;
    }

    List<LlmStreamEvent> decode(final SseParser.Event event) {
        if (ended
                || event.data() == null
                || event.data().isBlank()
                || "[DONE]".equals(event.data().strip())) {
            return List.of();
        }
        final Map<?, ?> frame;
        try {
            frame = mapper.fromString(Map.class, event.data());
        } catch (final RuntimeException ignored) {
            throw new LlmProtocolException("Invalid Google Interactions SSE JSON");
        }
        if (frame == null) {
            throw new LlmProtocolException("Invalid Google Interactions SSE event");
        }
        final var type = text(frame.get("event_type"));
        final var events = new ArrayList<LlmStreamEvent>();
        switch (type == null ? event.event() : type) {
            case "interaction.created" -> start(object(frame.get("interaction")), events);
            case "step.start" -> startStep(index(frame), object(frame.get("step")), events);
            case "step.delta" -> applyDelta(openStep(index(frame)), object(frame.get("delta")), events);
            case "step.stop" -> {
                final var index = index(frame);
                final var step = openStep(index);
                finishStep(step, events);
                open.remove(index);
                completed.put(index, step.wire);
                final var usage = usage(frame.get("usage"));
                if (usage != null) {
                    latestUsage = usage;
                }
            }
            case "interaction.completed" -> finish(frame, null, events);
            case "interaction.requires_action" -> finish(frame, "requires_action", events);
            case "error", "interaction.failed" -> {
                ended = true;
                final var error = errorMessage(frame.get("error"));
                events.add(new LlmStreamEvent.End(
                        "error", latestUsage, error == null ? "Google Interactions stream failed" : error));
            }
            case null, default -> {
                // Status updates, heartbeats and unrelated event types carry no assistant delta.
            }
        }
        return events;
    }

    LlmStreamEvent endOfStream(final BooleanSupplier cancelled) {
        if (ended) {
            return null;
        }
        ended = true;
        return cancelled != null && cancelled.getAsBoolean()
                ? new LlmStreamEvent.End("cancelled", latestUsage)
                : new LlmStreamEvent.End("error", latestUsage, "Google Interactions stream ended before completion");
    }

    private void start(final Map<String, Object> interaction, final List<LlmStreamEvent> events) {
        if (!started && !interaction.isEmpty()) {
            started = true;
            events.add(new LlmStreamEvent.Start(
                    text(interaction.get("id")),
                    text(interaction.get("model")),
                    epochSeconds(interaction.get("created"))));
        }
    }

    private void startStep(final int index, final Map<String, Object> wire, final List<LlmStreamEvent> events) {
        final var step = new Step(index, wire);
        if (step.type == null || completed.containsKey(index) || open.putIfAbsent(index, step) != null) {
            throw new LlmProtocolException("Invalid Google Interactions step.start");
        }
        switch (step.type) {
            case "model_output" -> emitParts(wire.get("content"), events, LlmStreamEvent.TextDelta::new);
            case "thought" -> emitParts(wire.get("summary"), events, LlmStreamEvent.ReasoningDelta::new);
            case "function_call" -> events.add(step.callDelta(null));
            default -> {
                // Keep server-side steps for replay without exposing them as client-side tool calls.
            }
        }
    }

    private void applyDelta(final Step step, final Map<String, Object> delta, final List<LlmStreamEvent> events) {
        if (delta.isEmpty()) {
            throw new LlmProtocolException("Invalid Google Interactions step.delta");
        }
        switch (step.type) {
            case "model_output" -> {
                step.appendPart("content", delta);
                emitText(delta, events, LlmStreamEvent.TextDelta::new);
            }
            case "thought" -> {
                if ("thought_signature".equals(delta.get("type")) && delta.get("signature") != null) {
                    step.wire.put("signature", delta.get("signature"));
                } else if ("thought_summary".equals(delta.get("type"))) {
                    final var content = object(delta.get("content"));
                    if (!content.isEmpty()) {
                        step.appendPart("summary", content);
                        emitText(content, events, LlmStreamEvent.ReasoningDelta::new);
                    }
                }
            }
            case "function_call" -> {
                if ("arguments_delta".equals(delta.get("type"))
                        && delta.get("arguments") instanceof String fragment
                        && !fragment.isEmpty()) {
                    step.arguments.append(fragment);
                    events.add(step.callDelta(fragment));
                }
            }
            default ->
                delta.forEach((key, value) -> {
                    if (!"type".equals(key)) {
                        step.wire.put(key, value);
                    }
                });
        }
    }

    private void finishStep(final Step step, final List<LlmStreamEvent> events) {
        step.flushText();
        if ("function_call".equals(step.type)) {
            hasCalls = true;
            if (step.arguments.isEmpty()) {
                final var arguments = step.wire.get("arguments");
                if (arguments == null) {
                    step.wire.put("arguments", Map.of());
                }
                events.add(step.callDelta(arguments == null ? "{}" : mapper.toString(arguments)));
            } else {
                final Map<?, ?> arguments;
                try {
                    arguments = mapper.fromString(Map.class, step.arguments.toString());
                } catch (final RuntimeException ignored) {
                    throw new LlmProtocolException("Invalid Google Interactions function arguments");
                }
                if (arguments == null) {
                    throw new LlmProtocolException("Google Interactions function arguments must be an object");
                }
                step.wire.put("arguments", arguments);
            }
        } else if ("model_output".equals(step.type) && stepError == null) {
            stepError = errorMessage(step.wire.get("error"));
        }
    }

    private void finish(final Map<?, ?> frame, final String defaultStatus, final List<LlmStreamEvent> events) {
        ended = true;
        final var interaction = object(frame.get("interaction"));
        start(interaction, events);
        final var status = text(interaction.getOrDefault("status", defaultStatus));
        var error = errorMessage(interaction.get("error"));
        if (error == null) {
            error = stepError;
        }
        if (error == null && !open.isEmpty()) {
            error = "Google Interactions completed with unfinished steps";
        }
        final var reason = finishReason(status, hasCalls, error);
        final var replay = steps(new ArrayList<>(completed.values()));
        if (error == null && !"error".equals(reason) && !"cancelled".equals(reason) && !replay.isEmpty()) {
            events.add(new LlmStreamEvent.Replay(STEPS_KEY, replay));
        }
        final var finalUsage = usage(interaction.get("usage"));
        if ("error".equals(reason) && error == null) {
            error = "Google Interactions stream failed";
        }
        events.add(new LlmStreamEvent.End(reason, finalUsage == null ? latestUsage : finalUsage, error));
    }

    private Step openStep(final int index) {
        final var step = open.get(index);
        if (step == null) {
            throw new LlmProtocolException("Google Interactions event references a step that is not open");
        }
        return step;
    }

    private static int index(final Map<?, ?> frame) {
        if (!(frame.get("index") instanceof Number n) || n.longValue() < 0 || n.longValue() > Integer.MAX_VALUE) {
            throw new LlmProtocolException("Invalid Google Interactions step index");
        }
        return n.intValue();
    }

    private static void emitParts(
            final Object parts, final List<LlmStreamEvent> events, final Function<String, LlmStreamEvent> wrap) {
        if (parts instanceof List<?> list) {
            list.forEach(part -> emitText(object(part), events, wrap));
        }
    }

    private static void emitText(
            final Map<?, ?> part, final List<LlmStreamEvent> events, final Function<String, LlmStreamEvent> wrap) {
        if ("text".equals(part.get("type")) && part.get("text") instanceof String text && !text.isEmpty()) {
            events.add(wrap.apply(text));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String text(final Object value) {
        return value instanceof String text ? text : null;
    }

    private static final class Step {
        private final int index;
        private final String type;
        private final Map<String, Object> wire;
        private final StringBuilder arguments = new StringBuilder();
        private List<Map<String, Object>> parts;
        private StringBuilder partText;

        private Step(final int index, final Map<String, Object> wire) {
            this.index = index;
            this.type = text(wire.get("type"));
            this.wire = new LinkedHashMap<>(wire);
        }

        private LlmStreamEvent.ToolCallDelta callDelta(final String fragment) {
            return new LlmStreamEvent.ToolCallDelta(index, text(wire.get("id")), text(wire.get("name")), fragment);
        }

        private void appendPart(final String field, final Map<String, Object> chunk) {
            if (parts == null) {
                parts = new ArrayList<>();
                if (wire.get(field) instanceof List<?> existing) {
                    for (final var part : existing) {
                        parts.add(new LinkedHashMap<>(object(part)));
                    }
                }
                wire.put(field, parts);
            }
            // Text chunks are continuations of a text part; keep structured/annotated parts intact.
            if (chunk.size() == 2 && "text".equals(chunk.get("type")) && chunk.get("text") instanceof String text) {
                if (partText == null) {
                    partText = new StringBuilder();
                    final var part = new LinkedHashMap<>(chunk);
                    part.put("text", partText);
                    parts.add(part);
                }
                partText.append(text);
            } else {
                flushText();
                parts.add(new LinkedHashMap<>(chunk));
            }
        }

        private void flushText() {
            if (partText != null) {
                parts.getLast().put("text", partText.toString());
                partText = null;
            }
        }
    }
}
