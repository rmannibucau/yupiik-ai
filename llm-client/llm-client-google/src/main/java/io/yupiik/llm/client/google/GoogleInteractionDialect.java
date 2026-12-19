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

import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.llm.client.LlmProtocolException;
import io.yupiik.llm.client.LlmResponseParseException;
import io.yupiik.llm.client.model.LlmMessage;
import io.yupiik.llm.client.model.LlmModel;
import io.yupiik.llm.client.model.LlmModels;
import io.yupiik.llm.client.model.LlmRequest;
import io.yupiik.llm.client.model.LlmResponse;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.model.LlmToolCall;
import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.spi.AbstractDialect;
import io.yupiik.llm.client.spi.ProviderSpec;
import io.yupiik.llm.client.spi.Streams;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Native, stateless Gemini {@code /v1/interactions} dialect. */
public final class GoogleInteractionDialect extends AbstractDialect {
    /** Assistant message extension containing ordered, opaque Google Interaction steps for replay. */
    public static final String STEPS_KEY = "google_interaction_steps";

    private Consumer<String> onRawLine;

    /**
     * Creates a dialect for a provider whose base URL is the full Interactions endpoint.
     *
     * @param mapper JSON mapper for the Google wire format.
     * @param client shared HTTP transport.
     * @param provider endpoint, API key and optional configuration.
     */
    public GoogleInteractionDialect(
            final JsonMapper mapper, final ExtendedHttpClient client, final ProviderSpec provider) {
        super(mapper, client, provider);
    }

    @Override
    public String name() {
        return "google-interactions";
    }

    public void setOnRawLine(final Consumer<String> onRawLine) {
        this.onRawLine = onRawLine;
    }

    @Override
    protected String chatRouteSuffix() {
        return "/interactions";
    }

    @Override
    protected void authenticate(final HttpRequest.Builder builder) {
        if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
            builder.header("x-goog-api-key", provider.apiKey());
        }
    }

    @Override
    public CompletionStage<LlmResponse> chat(final LlmRequest request) {
        return chat(request, null);
    }

    @Override
    public CompletionStage<LlmResponse> chat(final LlmRequest request, final BooleanSupplier cancelled) {
        try {
            if (cancelled != null && cancelled.getAsBoolean()) {
                return failed(new CancellationException());
            }
            return post(encodeRequest(request, false)).thenCompose(response -> {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    return failed(new CancellationException());
                }
                try {
                    return CompletableFuture.completedFuture(toResponse(parseResponse(Map.class, response)));
                } catch (final LlmResponseParseException e) {
                    return failed(e);
                }
            });
        } catch (final RuntimeException e) {
            return failed(e);
        }
    }

    @Override
    public CompletionStage<Flow.Publisher<LlmStreamEvent>> stream(
            final LlmRequest request, final BooleanSupplier cancelled) {
        try {
            return streamRaw(request, cancelled).thenCompose(attempt -> {
                if (!attempt.ok()) {
                    return streamError(attempt);
                }
                return CompletableFuture.completedFuture(subscriber -> {
                    final var decoder = new GoogleInteractionStreamDecoder(mapper);
                    Streams.toEvents(
                                    attempt.live(),
                                    cancelled,
                                    decoder::decode,
                                    () -> decoder.endOfStream(cancelled),
                                    onRawLine)
                            .subscribe(subscriber);
                });
            });
        } catch (final RuntimeException e) {
            return failed(e);
        }
    }

    @Override
    protected byte[] encodeRequest(final LlmRequest request, final boolean stream) {
        final var instructions = new ArrayList<String>();
        final var input = new ArrayList<Map<?, ?>>();
        final var callNames = new HashMap<String, String>();
        if (request.messages() != null) {
            for (final var message : request.messages()) {
                switch (message.role()) {
                    case "system", "developer" -> instructions.add(textOf(message.content()));
                    case "assistant" -> assistantSteps(message, input, callNames);
                    case "tool" -> {
                        final var result = new LinkedHashMap<String, Object>();
                        result.put("type", "function_result");
                        result.put("call_id", message.toolCallId());
                        put(result, "name", callNames.get(message.toolCallId()));
                        final var value = message.content();
                        result.put(
                                "result",
                                value instanceof Map<?, ?> || value instanceof List<?> || value instanceof String
                                        ? value
                                        : value == null ? "" : str(value));
                        put(result, "is_error", message.extensions().get("is_error"));
                        input.add(result);
                    }
                    default -> input.add(Map.of("type", "user_input", "content", content(message.content())));
                }
            }
        }

        final var payload = new LinkedHashMap<>(provider.options());
        if (request.extensions() != null) {
            payload.putAll(request.extensions());
        }
        final var generation = new LinkedHashMap<String, Object>();
        final var nativeGeneration = asMap(payload.get("generation_config"));
        if (nativeGeneration != null) {
            generation.putAll(nativeGeneration);
        }
        put(generation, "temperature", request.temperature());
        put(generation, "top_p", request.topP());
        put(generation, "max_output_tokens", request.maxTokens());
        put(generation, "stop_sequences", request.stop());
        put(generation, "tool_choice", "required".equals(request.toolChoice()) ? "any" : request.toolChoice());
        put(generation, "thinking_level", request.reasoningEffort());
        if (request.reasoningEffort() != null) {
            generation.putIfAbsent("thinking_summaries", "auto");
        }
        if (!generation.isEmpty()) {
            payload.put("generation_config", generation);
        }
        if (request.tools() != null && !request.tools().isEmpty()) {
            final var tools = new ArrayList<>();
            if (payload.get("tools") instanceof List<?> nativeTools) {
                tools.addAll(nativeTools);
            }
            for (final var tool : request.tools()) {
                final var function = new LinkedHashMap<String, Object>();
                function.put("type", "function");
                function.put("name", tool.name());
                put(function, "description", tool.description());
                put(function, "parameters", tool.parameters());
                tools.add(function);
            }
            payload.put("tools", tools);
        }
        put(payload, "response_format", request.responseFormat());
        if (!instructions.isEmpty()) {
            payload.put("system_instruction", String.join("\n\n", instructions));
        }
        payload.put("model", modelId(request.model()));
        payload.put("input", input);
        payload.put("stream", stream);
        // The entire conversation is supplied above. Never opt into server-side continuation/storage.
        payload.remove("previous_interaction_id");
        payload.remove("continuation_token");
        payload.remove("background");
        payload.put("store", false);
        return mapper.toBytes(payload);
    }

    private void assistantSteps(
            final LlmMessage message, final List<Map<?, ?>> input, final Map<String, String> callNames) {
        // Native steps already contain the text and calls, including any associated provider metadata.
        final var replay = steps(message.extensions().get(STEPS_KEY));
        if (!replay.isEmpty()) {
            for (final var step : replay) {
                if ("function_call".equals(step.get("type"))) {
                    callNames.put(str(step.get("id")), str(step.get("name")));
                }
            }
            input.addAll(replay);
            return;
        }
        final var content = content(message.content());
        if (!content.isEmpty()) {
            input.add(Map.of("type", "model_output", "content", content));
        }
        if (message.toolCalls() != null) {
            for (final var call : message.toolCalls()) {
                if (call.function() != null) {
                    final var function = call.function();
                    final var arguments = function.arguments();
                    callNames.put(call.id(), function.name());
                    input.add(Map.of(
                            "type",
                            "function_call",
                            "id",
                            call.id(),
                            "name",
                            function.name(),
                            "arguments",
                            arguments == null || arguments.isBlank() ? Map.of() : parse(Map.class, arguments)));
                }
            }
        }
    }

    private static List<?> content(final Object value) {
        if (value instanceof List<?> parts) {
            return parts;
        }
        return value == null || "".equals(value) ? List.of() : List.of(Map.of("type", "text", "text", str(value)));
    }

    private LlmResponse toResponse(final Map<?, ?> interaction) {
        if (interaction == null
                || (!(interaction.get("steps") instanceof List<?>) && interaction.get("status") == null)) {
            throw new LlmProtocolException("Google Interactions response is missing its steps and status");
        }
        final var steps = steps(interaction.get("steps"));
        final var text = new StringBuilder();
        final var calls = new ArrayList<LlmToolCall>();
        String error = errorMessage(interaction.get("error"));
        for (final var step : steps) {
            switch ((String) step.get("type")) {
                case "model_output" -> {
                    text.append(textOf(step.get("content")));
                    if (error == null) {
                        error = errorMessage(step.get("error"));
                    }
                }
                case "function_call" ->
                    calls.add(new LlmToolCall(
                            str(step.get("id")),
                            "function",
                            new LlmToolCall.FunctionCall(
                                    str(step.get("name")),
                                    mapper.toString(step.containsKey("arguments") ? step.get("arguments") : Map.of())),
                            calls.size()));
                default -> {
                    // Thought signatures, server-side tools and future steps remain opaque in the extension.
                }
            }
        }
        final var message = new LlmMessage(
                "assistant",
                text.toString(),
                null,
                calls.isEmpty() ? null : calls,
                null,
                steps.isEmpty() ? Map.of() : Map.of(STEPS_KEY, steps));
        final var finish = finishReason(str(interaction.get("status")), !calls.isEmpty(), error);
        return new LlmResponse(
                str(interaction.get("id")),
                str(interaction.get("model")),
                epochSeconds(interaction.get("created")),
                List.of(new LlmResponse.LlmChoice(0, message, finish)),
                usage(interaction.get("usage")),
                error == null ? Map.of() : Map.of("error", Map.of("message", error)));
    }

    @Override
    public CompletionStage<LlmModels> models() {
        return modelsPage(null, new ArrayList<>(), new HashSet<>());
    }

    private CompletionStage<LlmModels> modelsPage(
            final String token, final List<LlmModel> models, final Set<String> seenTokens) {
        return getModels(token, null).thenCompose(response -> {
            try {
                final var root = parseResponse(Map.class, response);
                if (root == null) {
                    return failed(new LlmProtocolException("Google models response must be an object"));
                }
                if (root.get("models") instanceof List<?> items) {
                    for (final var item : items) {
                        final var model = asMap(item);
                        if (model != null && model.get("name") instanceof String name && !name.isBlank()) {
                            models.add(new LlmModel(modelId(name), "google", null, "google", model));
                        }
                    }
                }
                final var next = str(root.get("nextPageToken"));
                if (next == null || next.isBlank()) {
                    return CompletableFuture.completedFuture(new LlmModels(models));
                }
                if (!seenTokens.add(next)) {
                    return failed(new LlmProtocolException("Google models pagination repeated a page token"));
                }
                return modelsPage(next, models, seenTokens);
            } catch (final LlmResponseParseException e) {
                return failed(e);
            }
        });
    }

    @Override
    protected HttpRequest modelsRequest(final String pageToken, final String limit) {
        final var request = super.modelsRequest(null, null);
        if (pageToken == null) {
            return request;
        }
        return HttpRequest.newBuilder(request, (name, value) -> true)
                .uri(URI.create(request.uri() + "?pageToken=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8)))
                .build();
    }

    private static String modelId(final String model) {
        return model != null && model.startsWith("models/") ? model.substring("models/".length()) : model;
    }

    private static void put(final Map<String, Object> target, final String key, final Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    static List<Map<?, ?>> steps(final Object value) {
        if (!(value instanceof List<?> items)) {
            return List.of();
        }
        final var steps = new ArrayList<Map<?, ?>>(items.size());
        for (final var item : items) {
            if (item instanceof Map<?, ?> step
                    && step.get("type") instanceof String type
                    && !"user_input".equals(type)
                    && !"system_input".equals(type)
                    && !"function_result".equals(type)) {
                steps.add(step);
            }
        }
        return List.copyOf(steps);
    }

    static Usage usage(final Object value) {
        if (!(value instanceof Map<?, ?> usage)) {
            return null;
        }
        return new Usage(
                number(usage.get("total_input_tokens")),
                number(usage.get("total_output_tokens")),
                number(usage.get("total_tokens")),
                number(usage.get("total_cached_tokens")),
                null,
                number(usage.get("total_thought_tokens")),
                null);
    }

    static Long epochSeconds(final Object value) {
        if (value instanceof String timestamp) {
            try {
                return Instant.parse(timestamp).getEpochSecond();
            } catch (final DateTimeParseException ignored) {
                return null;
            }
        }
        return number(value);
    }

    private static Long number(final Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    static String finishReason(final String status, final boolean calls, final String error) {
        if (error != null) {
            return "error";
        }
        return switch (status) {
            case "requires_action" -> "tool_calls";
            case "incomplete" -> "length";
            case "failed" -> "error";
            case "completed" -> calls ? "tool_calls" : "stop";
            case null -> calls ? "tool_calls" : "stop";
            default -> status;
        };
    }

    static String errorMessage(final Object error) {
        if (error instanceof Map<?, ?> status) {
            return status.get("message") instanceof String message ? message : "Google Interactions reported an error";
        }
        return error instanceof String message ? message : null;
    }
}
