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
 * One entry of the websearch provider chain: the provider to use, whether it participates in the
 * fallback, and optional per-provider endpoint/credential overrides.
 */
@JsonModel
public record WebSearchProviderConfiguration(
        @Property(
                required = true,
                documentation = "Search provider ID. Use `EXA`, `PARALLEL`, `FIRECRAWL`, or `TINYFISH`.")
        WebSearchProvider provider,

        @Property(
                defaultValue = "true",
                documentation = "Try this provider when its position in the fallback list is reached. On by default.")
        boolean enabled,

        @Property(documentation = "Optional search endpoint URL. Omit to use the provider's public MCP endpoint.")
        String url,

        @Property(
                documentation =
                        "API key for this provider. If omitted, YCA looks for the corresponding environment variable: `EXA_API_KEY`, "
                                + "`PARALLEL_API_KEY`, `FIRECRAWL_API_KEY`, or `TINYFISH_API_KEY`. Without a key, requests are anonymous.")
        String apiKey,

        @Property(
                documentation =
                        "Additional HTTP headers for every request to this provider, one `KEY=VALUE` entry per header.")
        List<String> headers) {}
