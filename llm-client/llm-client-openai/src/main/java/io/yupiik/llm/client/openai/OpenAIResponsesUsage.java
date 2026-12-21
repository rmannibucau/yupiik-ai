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

import io.yupiik.llm.client.model.Usage;
import io.yupiik.llm.client.model.UsageExtensions;
import java.util.LinkedHashMap;
import java.util.Map;

/** Normalizes the Responses API usage object regardless of how it was delivered. */
final class OpenAIResponsesUsage {
    private OpenAIResponsesUsage() {}

    static Usage normalize(final Object value) {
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
     * @return the string-keyed fields of the usage object.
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
