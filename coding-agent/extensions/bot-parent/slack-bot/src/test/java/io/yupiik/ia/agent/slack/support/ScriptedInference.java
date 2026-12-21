/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.slack.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.slack.support.ControlledHttpClient.Reply;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

/** Serves the scenario's completions through the same HTTP/SSE boundary as a model provider. */
public abstract class ScriptedInference {
    protected final JsonMapper json;
    private final AtomicInteger rounds = new AtomicInteger();

    protected ScriptedInference(final JsonMapper json) {
        this.json = json;
    }

    public HttpClient client() {
        return ControlledHttpClient.scripted(this::respond, this::handlesBlocking);
    }

    public int rounds() {
        return rounds.get();
    }

    private Reply respond(final HttpRequest request) {
        if (handlesBlocking(request)) {
            return blockingReply(request);
        }
        assertEquals("model.invalid", request.uri().getHost());
        if ("GET".equals(request.method()) && "/v1/models".equals(request.uri().getPath())) {
            return new Reply("application/json", "{\"data\":[]}");
        }
        assertEquals("POST", request.method());
        assertEquals("/v1/chat/completions", request.uri().getPath());
        return complete(rounds.incrementAndGet(), requestBody(request));
    }

    protected abstract Reply complete(int round, String text);

    protected boolean handlesBlocking(final HttpRequest request) {
        return false;
    }

    protected Reply blockingReply(final HttpRequest request) {
        throw new AssertionError("Unexpected HTTP request: " + request.uri());
    }

    protected Reply completion(final int round, final Map<String, Object> delta, final boolean last) {
        final var id = "completion-" + round;
        final var chunk = Map.of("id", id, "choices", List.of(Map.of("index", 0, "delta", delta)));
        final var finish = Map.of(
                "id",
                id,
                "choices",
                List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", last ? "stop" : "tool_calls")));
        return new Reply(
                "text/event-stream",
                "data: " + json.toString(chunk) + "\n\ndata: " + json.toString(finish) + "\n\ndata: [DONE]\n\n");
    }

    protected Map<String, Object> toolCall(final String id, final String name, final Map<String, Object> arguments) {
        return Map.of(
                "role",
                "assistant",
                "tool_calls",
                List.of(Map.of(
                        "index",
                        0,
                        "id",
                        id,
                        "type",
                        "function",
                        "function",
                        Map.of("name", name, "arguments", json.toString(arguments)))));
    }

    protected void assertToolResult(
            final List<Map<String, Object>> messages, final String callId, final String canary, final boolean slack) {
        assertTrue(messages.stream()
                .anyMatch(message -> "assistant".equals(message.get("role"))
                        && message.get("tool_calls") instanceof List<?> calls
                        && calls.stream().anyMatch(call -> callId.equals(((Map<?, ?>) call).get("id")))));
        final var results = messages.stream()
                .filter(message -> "tool".equals(message.get("role")) && callId.equals(message.get("tool_call_id")))
                .toList();
        assertEquals(1, results.size(), "Real tool_result must match the model's original call ID");
        final var result = (String) results.getFirst().get("content");
        assertTrue(result.contains(canary), "Canary must reach inference inside tool_result, not just a prompt");
        if (slack) {
            assertEquals("ok", object(json, result).get("status"));
            assertTrue(result.contains("\"untrusted\":true"));
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(final JsonMapper mapper, final String text) {
        return (Map<String, Object>) mapper.fromString(Object.class, text);
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> objects(final Object value) {
        return (List<Map<String, Object>>) value;
    }

    protected static String requestBody(final HttpRequest request) {
        final var bytes = new ByteArrayOutputStream();
        final var text = new CompletableFuture<String>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(final Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final ByteBuffer buffer) {
                final var chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(final Throwable error) {
                text.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                text.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return text.join();
    }
}
