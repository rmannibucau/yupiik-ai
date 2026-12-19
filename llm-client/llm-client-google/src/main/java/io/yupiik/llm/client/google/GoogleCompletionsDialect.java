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
import io.yupiik.llm.client.LlmHttpFailureException;
import io.yupiik.llm.client.model.LlmRequest;
import io.yupiik.llm.client.model.LlmResponse;
import io.yupiik.llm.client.model.LlmStreamEvent;
import io.yupiik.llm.client.openai.OpenAICompletionsDialect;
import io.yupiik.llm.client.spi.ProviderSpec;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Chat Completions compatibility for Google's Gemini API. */
public final class GoogleCompletionsDialect extends OpenAICompletionsDialect {
    private static final Pattern OPENAI_PATH = Pattern.compile("/v1(?:beta)?/openai(?:/chat/completions)?/?");
    private static final String UNKNOWN_STORE =
            "Invalid JSON payload received. Unknown name \"store\": Cannot find field.";

    private volatile boolean storeUnsupported;

    public GoogleCompletionsDialect(
            final JsonMapper mapper, final ExtendedHttpClient client, final ProviderSpec provider) {
        super(mapper, client, provider);
    }

    /** Returns whether the URL is an official Gemini OpenAI API base or chat completions endpoint. */
    public static boolean isGoogleOpenAIUrl(final String url) {
        if (url == null) {
            return false;
        }
        try {
            final var uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "generativelanguage.googleapis.com".equalsIgnoreCase(uri.getHost())
                    && uri.getRawUserInfo() == null
                    && OPENAI_PATH.matcher(uri.getRawPath()).matches();
        } catch (final IllegalArgumentException ignored) {
            return false;
        }
    }

    @Override
    public CompletionStage<LlmResponse> chat(final LlmRequest request, final BooleanSupplier cancelled) {
        return withStoreFallback(request, cancelled, candidate -> super.chat(candidate, cancelled));
    }

    @Override
    public CompletionStage<Flow.Publisher<LlmStreamEvent>> stream(
            final LlmRequest request, final BooleanSupplier cancelled) {
        return withStoreFallback(request, cancelled, candidate -> super.stream(candidate, cancelled));
    }

    private <T> CompletionStage<T> withStoreFallback(
            final LlmRequest request,
            final BooleanSupplier cancelled,
            final Function<LlmRequest, CompletionStage<T>> send) {
        if (request == null
                || (request.store() == null
                        && (request.extensions() == null
                                || !request.extensions().containsKey("store")))) {
            return send.apply(request);
        }
        if (storeUnsupported) {
            return send.apply(withoutStore(request));
        }

        final var result = new CompletableFuture<T>();
        send.apply(request).whenComplete((value, error) -> {
            try {
                if (error == null) {
                    result.complete(value);
                } else if (isUnknownStore(error)) {
                    // This is a provider capability, even if this caller no longer needs a response.
                    storeUnsupported = true;
                    if (result.isDone() || (cancelled != null && cancelled.getAsBoolean())) {
                        result.completeExceptionally(error);
                    } else {
                        send.apply(withoutStore(request)).whenComplete((retried, retryError) -> {
                            if (retryError == null) {
                                result.complete(retried);
                            } else {
                                result.completeExceptionally(retryError);
                            }
                        });
                    }
                } else {
                    result.completeExceptionally(error);
                }
            } catch (final RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    private boolean isUnknownStore(final Throwable error) {
        var cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (!(cause instanceof LlmHttpFailureException failure) || failure.status() != 400) {
            return false;
        }
        try {
            final var body = mapper.fromString(Object.class, failure.body());
            final var envelope = body instanceof List<?> list && list.size() == 1 ? list.getFirst() : body;
            return envelope instanceof Map<?, ?> root
                    && root.get("error") instanceof Map<?, ?> googleError
                    && UNKNOWN_STORE.equals(googleError.get("message"));
        } catch (final RuntimeException ignored) {
            // Malformed or unrecognized bodies keep the original classified failure.
            return false;
        }
    }

    private static LlmRequest withoutStore(final LlmRequest request) {
        var extensions = request.extensions();
        if (extensions != null && extensions.containsKey("store")) {
            extensions = new LinkedHashMap<>(extensions);
            extensions.remove("store");
        }
        return new LlmRequest(
                request.model(),
                request.messages(),
                request.temperature(),
                request.topP(),
                request.maxTokens(),
                request.stop(),
                request.tools(),
                request.toolChoice(),
                request.responseFormat(),
                request.reasoningEffort(),
                request.stream(),
                null,
                extensions);
    }
}
