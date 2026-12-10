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

/**
 * Codex-flavored capability knobs of a provider. These are internal consumer options that are
 * never merged into the wire request payload (unlike {@link ProviderConfiguration#providerSpecificOptions()}),
 * so they cannot live in the wire-passed options bag.
 */
@JsonModel
public record CodexCapabilities(
        @Property(
                defaultValue = "160",
                documentation = "Codex client version YCA uses to decide which models are available. Defaults to 160.")
        int clientVersion,

        @Property(
                defaultValue = "false",
                documentation =
                        "Ask a compatible API for encrypted reasoning so it can carry reasoning across turns. Off by default."
                                + " Leave it off for endpoints that reject reasoning.encrypted_content.")
        boolean includeReasoning,

        @Property(
                defaultValue = "false",
                documentation =
                        "Query the Codex account's usage and rate limits for /usage and the sidebar quota gauge. Off by default."
                                + " Requires a Codex backend URL and a saved login for this provider (see /codex login).")
        boolean enableUsage) {}
