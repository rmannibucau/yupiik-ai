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
package io.yupiik.llm.client.openai;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.LlmToolCallPairingException;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.model.UsageExtensions;
import io.yupiik.llm.client.spi.SseParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Stateful decoder for one OpenAI Responses SSE stream.
 * Create a fresh instance for each stream; instances must not be shared across concurrent streams.
 * The supplied mapper remains owned by the caller.
 */
public final class OpenAIResponsesStreamDecoder {
    private static final Logger LOGGER = Logger.getLogger(OpenAIResponsesStreamDecoder.class.getName());

    private final JsonMapper mapper;
    private final Map<Integer, MutableToolCallState> streamArgState = new LinkedHashMap<>();
    private final MutableReasoningState reasoningState = new MutableReasoningState();
    private boolean mappingWarningLogged;

    /**
     * @param mapper JSON mapper used to decode SSE payloads, owned by the caller.
     */
    public OpenAIResponsesStreamDecoder(final JsonMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /**
     * Decodes one SSE event, ignoring malformed payloads with at most one payload-free warning per stream.
     *
     * @param event the wire event.
     * @return the neutral events emitted by this frame.
     * @throws LlmProtocolException when the named and payload Responses event types conflict.
     */
    @SuppressWarnings("unchecked")
    public List<LlmStreamEvent> decode(final SseParser.Event event) {
        if (event.data() == null) {
            return List.of();
        }
        try {
            return decode(event.event(), mapper.fromString(Map.class, event.data()));
        } catch (final LlmProtocolException e) {
            throw e;
        } catch (final RuntimeException e) {
            warnMapEventFailure();
            return List.of();
        }
    }

    /**
     * Decodes an already parsed payload without reparsing it, using this stream's coalescing state.
     * An absent, blank, or generic {@code message} SSE name falls back to the payload's {@code type}.
     *
     * @param eventType the SSE event name, or null when absent.
     * @param root the decoded event payload.
     * @return the neutral events emitted by this frame.
     * @throws LlmProtocolException when the named and payload Responses event types conflict.
     */
    public List<LlmStreamEvent> decode(final String eventType, final Map<String, Object> root) {
        if (root == null) {
            return List.of();
        }
        final var bodyType = root.get("type") instanceof String value ? value : null;
        if (eventType != null
                && eventType.startsWith("response.")
                && bodyType != null
                && bodyType.startsWith("response.")
                && !eventType.equals(bodyType)) {
            throw new LlmProtocolException("Conflicting Responses SSE event name and payload type");
        }
        final var type = eventType == null || eventType.isBlank() || "message".equals(eventType)
                ? (bodyType == null ? "" : bodyType)
                : eventType;
        try {
            final var result = new ArrayList<LlmStreamEvent>();
            switch (type) {
                case "response.output_text.delta" -> {
                    final var text = str(root.get("delta"));
                    if (text != null && !text.isEmpty()) {
                        result.add(new LlmStreamEvent.TextDelta(text));
                    }
                }
                case "response.reasoning_summary_part.added" -> reasoningState.observePart(root);
                case "response.reasoning_text.delta", "response.reasoning_summary_text.delta" -> {
                    // reasoning models stream either the full reasoning text or (more
                    // commonly on gateways) only its summary: both are the model thinking
                    final var text = str(root.get("delta"));
                    if (text != null && !text.isEmpty()) {
                        reasoningState.observePart(root);
                        if (reasoningState.startText()) {
                            result.add(new LlmStreamEvent.ReasoningDelta("\n\n"));
                        }
                        result.add(new LlmStreamEvent.ReasoningDelta(text));
                    }
                }
                case "response.function_call_arguments.delta" -> {
                    final var text = str(root.get("delta"));
                    // use the item's real output_index (not a constant) so the coalescing subscriber
                    // can match this fragment to the output_item that carries the name; index 0 would
                    // collide across tool calls in a multi-call turn and drop the leading arguments
                    // (eg. the 'command' of a bash call), leaving command empty.
                    final var outputIndex = root.get("output_index") instanceof Number n ? n.intValue() : 0;
                    final var state = streamArgState.computeIfAbsent(outputIndex, i -> new MutableToolCallState());
                    // the delta event carries only item_id (a provisional id, never the canonical call_id):
                    // record it as a fallback but never overwrite an authoritative id already known.
                    state.offerItemId(str(root.get("item_id")));
                    final var id = state.bestId();
                    // a delta delivery signals the arguments streamed incrementally, so the assembled
                    // arguments on a later .done / output_item.done must be suppressed, never double-appended.
                    if (id != null) {
                        state.markArgumentsDelivered();
                    }
                    result.add(new LlmStreamEvent.ToolCallDelta(outputIndex, id, null, text == null ? "" : text));
                }
                case "response.function_call_arguments.done" -> {
                    final var outputIndex = root.get("output_index") instanceof Number n ? n.intValue() : 0;
                    final var state = streamArgState.computeIfAbsent(outputIndex, i -> new MutableToolCallState());
                    state.offerItemId(str(root.get("item_id")));
                    final var assembled = str(root.get("arguments"));
                    if (assembled != null
                            && !assembled.isEmpty()
                            && !state.argumentsDelivered()
                            && state.bestId() != null) {
                        state.markArgumentsDelivered();
                        result.add(new LlmStreamEvent.ToolCallDelta(outputIndex, state.bestId(), null, assembled));
                    }
                }
                case "response.output_item.added", "response.output_item.done" -> {
                    if (root.get("item") instanceof Map<?, ?> item) {
                        final var itemType = str(item.get("type"));
                        if ("function_call".equals(itemType)) {
                            // output_item.added carries the name; output_item.done carries the fully
                            // assembled arguments.
                            final var outputIndex = root.get("output_index") instanceof Number n ? n.intValue() : 0;
                            final var state =
                                    streamArgState.computeIfAbsent(outputIndex, i -> new MutableToolCallState());
                            // the item carries the authoritative call_id (when present) which upgrades any
                            // provisional item_id seen on argument-delta events; fall back to item.id for
                            // gateways that only emit id.
                            state.offerAuthoritativeCallId(str(item.get("call_id")));
                            state.offerItemId(str(item.get("id")));
                            final var id = state.bestId();
                            result.add(new LlmStreamEvent.ToolCallDelta(outputIndex, id, str(item.get("name")), null));
                            final var assembled = str(item.get("arguments"));
                            if ("response.output_item.done".equals(type)
                                    && assembled != null
                                    && !assembled.isEmpty()
                                    && id != null
                                    && !state.argumentsDelivered()) {
                                // no incremental delta was seen for this call: emit the assembled
                                // arguments so the coalesced tool call is complete (prevents an empty
                                // 'command is required' failure when a provider skips the delta events).
                                state.markArgumentsDelivered();
                                result.add(new LlmStreamEvent.ToolCallDelta(outputIndex, id, null, assembled));
                            }
                        } else if ("response.output_item.done".equals(type) && "reasoning".equals(itemType)) {
                            // A completed reasoning item: the displayable summaries already streamed as
                            // response.reasoning_summary_text.delta, but the item also carries the opaque
                            // encrypted_content blob that must be replayed verbatim on later turns for the
                            // same model to recover its reasoning continuity. Surface it so the loop can
                            // persist and re-emit it (never displayed).
                            final var enc = str(item.get("encrypted_content"));
                            if (enc != null && !enc.isEmpty()) {
                                result.add(new LlmStreamEvent.ReasoningItem(str(item.get("id")), summaryOf(item), enc));
                            }
                        }
                    }
                }
                case "response.completed" -> {
                    streamArgState.clear();
                    result.add(new LlmStreamEvent.End("stop", terminalUsage(root)));
                }
                case "response.incomplete" -> {
                    // Only a genuine output-token exhaustion is a truncation. A response.incomplete
                    // with any other reason (content_filter, max_messages, steered, ...) is NOT the
                    // model being cut off by its output budget: surfacing it as finish_reason=length
                    // would make the agent loop retry it as a truncation (continueOnTruncation) and
                    // burn the truncation budget hiding a real problem. Map only max_output_tokens to
                    // "length"; keep the upstream reason verbatim otherwise so isTruncation() leaves it
                    // alone and the turn can end/route normally.
                    final var incompleteReason = incompleteReason(root);
                    streamArgState.clear();
                    result.add(new LlmStreamEvent.End(
                            "max_output_tokens".equals(incompleteReason) ? "length" : incompleteReason,
                            terminalUsage(root)));
                }
                case "response.failed", "response.error", "error" -> {
                    final var source = root.get("response") instanceof Map<?, ?> response ? response : root;
                    final var error = source.get("error") instanceof Map<?, ?> details ? details : root;
                    if (("validation_error".equals(error.get("code"))
                                    || "validation_error".equals(error.get("type"))
                                    || "invalid_request_error".equals(error.get("type")))
                            && LlmToolCallPairingException.isMissingCall(str(error.get("message")))) {
                        throw new LlmToolCallPairingException();
                    }
                    // An HTTP-layer/backend failure is not output-token exhaustion: map it to "error"
                    // (a never-truncating reason) so it is not retried through the truncation path.
                    // Keep optional provider details without changing the bounded empty-completion retry.
                    streamArgState.clear();
                    result.add(new LlmStreamEvent.End("error", null, streamErrorMessage(root)));
                }
                default -> {
                    // ignore unknown event types
                }
            }
            return result;
        } catch (final LlmProtocolException e) {
            throw e;
        } catch (final RuntimeException e) {
            warnMapEventFailure();
            return List.of();
        }
    }

    private void warnMapEventFailure() {
        if (mappingWarningLogged) {
            return;
        }
        mappingWarningLogged = true;
        // Neither the payload nor exception details are safe to log: both can contain secrets.
        LOGGER.warning("failed to map streamed responses frame; malformed payload ignored");
    }

    private static String str(final Object value) {
        return value == null ? null : value.toString();
    }

    /** Retains structural boundaries without inserting whitespace between chunks of the same part. */
    private static final class MutableReasoningState {
        private Object item;
        private Integer part;
        private boolean textSeen;
        private boolean separatorPending;

        private void observePart(final Map<String, Object> root) {
            final var nextItem = root.get("item_id") != null ? root.get("item_id") : root.get("output_index");
            final var index = root.get("summary_index") instanceof Number summary ? summary : root.get("content_index");
            final var nextPart = index instanceof Number number ? number.intValue() : null;
            final var itemChanged = nextItem != null && item != null && !nextItem.equals(item);
            if (textSeen && (itemChanged || (nextPart != null && part != null && !nextPart.equals(part)))) {
                separatorPending = true;
            }
            if (nextItem != null) {
                item = nextItem;
            }
            if (itemChanged || nextPart != null) {
                part = nextPart;
            }
        }

        private boolean startText() {
            textSeen = true;
            final var separate = separatorPending;
            separatorPending = false;
            return separate;
        }
    }

    private static String streamErrorMessage(final Map<String, Object> root) {
        final var source = root.get("response") instanceof Map<?, ?> response ? response : root;
        final var error = source.get("error") instanceof Map<?, ?> details ? details : root;
        final var message = error.get("message") instanceof String text && !text.isBlank() ? text : null;
        final var code = error.get("code") instanceof String text && !text.isBlank() ? text : null;
        if (message == null) {
            return code;
        }
        return code == null ? message : code + ": " + message;
    }

    /**
     * Per-output-index coalescing state for a streaming Responses tool call, keyed by output index in
     * the event mapper. Tracks the best known neutral tool-call id (an
     * authoritative {@code call_id} from a function_call item wins over the provisional {@code item_id}
     * carried by argument-delta events) and whether nonempty argument content has already been delivered,
     * so the completion events only emit assembled arguments as a fallback and never double-append.
     */
    private static final class MutableToolCallState {
        private String bestId;
        private boolean argumentsDelivered;

        /** Registers an authoritative {@code call_id}; upgrades any provisional id, never downgrades. */
        private void offerAuthoritativeCallId(final CharSequence callId) {
            if (callId != null && !callId.isEmpty()) {
                bestId = callId.toString();
            }
        }

        /** Registers a provisional {@code item_id} only when no authoritative id is known yet. */
        private void offerItemId(final CharSequence itemId) {
            if (bestId == null && itemId != null && !itemId.isEmpty()) {
                bestId = itemId.toString();
            }
        }

        private String bestId() {
            return bestId;
        }

        private boolean argumentsDelivered() {
            return argumentsDelivered;
        }

        private void markArgumentsDelivered() {
            argumentsDelivered = true;
        }
    }

    /**
     * Extracts the displayable {@code summary} array of a reasoning item as wire-shaped map parts
     * ({@code {type:"summary_text",text:"..."}}), for replaying the reasoning item verbatim. Returns an
     * empty list when the item carries no summary.
     */
    private static List<Map<String, Object>> summaryOf(final Map<?, ?> item) {
        final var raw = item.get("summary");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        final var out = new ArrayList<Map<String, Object>>();
        for (final var part : list) {
            if (part instanceof Map<?, ?> map) {
                final var asMap = new LinkedHashMap<String, Object>();
                for (final var e : map.entrySet()) {
                    asMap.put(String.valueOf(e.getKey()), e.getValue());
                }
                out.add(asMap);
            }
        }
        return out;
    }

    /**
     * Resolves the usage of a terminal {@code response.completed}/{@code response.incomplete} event.
     * The official Responses API and the Codex backend nest the usage under {@code response.usage},
     * while some gateways and older clients emit it at the event root. Prefer the nested shape (the
     * canonical one) and fall back to the top-level key.
     *
     * @param root the decoded event payload.
     * @return the resolved usage, {@link Usage#EMPTY} when neither shape carries one.
     */
    private static Usage terminalUsage(final Map<String, Object> root) {
        if (root.get("response") instanceof Map<?, ?> response && response.get("usage") instanceof Map<?, ?> nested) {
            return usage(nested);
        }
        return usage(root.get("usage"));
    }

    /**
     * Resolves the {@code incomplete_details.reason} of a terminal {@code response.incomplete} event.
     * The official Responses API and the Codex backend nest it under {@code response.incomplete_details},
     * while some gateways emit it at the event root. {@code null} when neither shape carries one (the
     * absence of details is intentionally indistinguishable from an unknown reason: neither is a
     * truncation).
     *
     * @param root the decoded event payload.
     * @return the reason string, or {@code null} when unknown/absent.
     */
    private static String incompleteReason(final Map<String, Object> root) {
        final Object details = root.get("response") instanceof Map<?, ?> response
                ? response.get("incomplete_details")
                : root.get("incomplete_details");
        if (details instanceof Map<?, ?> map) {
            final var reason = map.get("reason");
            return reason == null ? null : str(reason);
        }
        return null;
    }

    private static Usage usage(final Object value) {
        if (value instanceof Map<?, ?> map) {
            final Long cacheRead = map.get("input_tokens_details") instanceof Map<?, ?> details
                            && details.get("cached_tokens") instanceof Number n
                    ? n.longValue()
                    : null;
            final var completion = number(map.get("output_tokens"));
            final Long reasoning = map.get("output_tokens_details") instanceof Map<?, ?> details
                            && details.get("reasoning_tokens") instanceof Number n
                    ? Long.valueOf(n.longValue())
                    : map.get("reasoning_tokens") instanceof Number n ? n.longValue() : null;
            return new Usage(
                    number(map.get("input_tokens")),
                    completion,
                    number(map.get("total_tokens")),
                    cacheRead,
                    null,
                    reasoning,
                    UsageExtensions.generationTimeMs(extensions(map), completion));
        }
        return Usage.EMPTY;
    }

    /**
     * The usage payload seen as a plain string keyed map, so the non standard timing fields published
     * by some gateways can be read back. Only the entries of the usage object itself are kept.
     *
     * @param map the usage payload.
     * @return the non standard fields, {@code null} when the payload is not a plain object.
     */
    private static Map<String, Object> extensions(final Map<?, ?> map) {
        final var extensions = new LinkedHashMap<String, Object>(map.size());
        map.forEach((key, value) -> {
            if (key instanceof final String name) {
                extensions.put(name, value);
            }
        });
        return extensions;
    }

    private static long number(final Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }
}
