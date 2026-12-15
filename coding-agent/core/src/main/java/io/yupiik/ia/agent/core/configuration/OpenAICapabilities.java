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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/**
 * OpenAI-flavored capability knobs of a provider (Completions, Responses and Codex, as applicable).
 * These are typed internal consumer options
 * that are never merged into the wire request payload (unlike
 * {@link ProviderConfiguration#providerSpecificOptions()}).
 */
@JsonModel
public record OpenAICapabilities(
        @Property(
                documentation =
                        "Choose how YCA sends a stable session ID so compatible providers can reuse cached prompts. When unset,"
                                + " Codex uses session-id and prompt_cache_key, Responses uses x-session-id and prompt_cache_key, and"
                                + " OpenCode free uses prompt_cache_key. Other APIs have no default keys. Set enabledKeys to an empty list"
                                + " to turn this off.")
        SessionIdCapabilities sessionId,

        @Property(
                defaultValue = "false",
                documentation =
                        "Send a new x-client-request-id HTTP header value on each request. This ID is separate from the stable"
                                + " session ID. Off by default.")
        boolean xClientRequestIdEnabled,

        @Property(
                defaultValue = "false",
                documentation =
                        "Send retained assistant reasoning back to the server as reasoning_content. Off by default. Enable only"
                                + " for compatible Chat Completions servers; other APIs ignore this setting.")
        boolean replayReasoning,

        @Property(
                defaultValue = "null",
                documentation =
                        "Set to false to receive the completed Chat Completions reply all at once rather than stream it. Unset"
                                + " keeps normal streaming behavior. Does not affect other APIs or requests that already run without"
                                + " streaming.")
        Boolean streamingEnabled) {

    public OpenAICapabilities(
            final SessionIdCapabilities sessionId,
            final boolean xClientRequestIdEnabled,
            final boolean replayReasoning) {
        this(sessionId, xClientRequestIdEnabled, replayReasoning, null);
    }

    public OpenAICapabilities(final SessionIdCapabilities sessionId, final boolean xClientRequestIdEnabled) {
        this(sessionId, xClientRequestIdEnabled, false);
    }

    /** The OpenAPI session-affinity knobs: the ordered list of keys under which the session UUID is emitted. */
    @JsonModel
    public record SessionIdCapabilities(
            @Property(
                    documentation =
                            "Ordered names used to send the same ID for each request in a session. prompt_cache_key is sent in the"
                                    + " request body on supported APIs; other names are HTTP headers. Omit the list to use the API's defaults,"
                                    + " or set it to an empty list to send no session keys.")
            List<String> enabledKeys) {}
}
