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
 * Provider-tunable system prompt sections. Unlike {@link ProviderConfiguration#providerSpecificOptions()},
 * which is merged raw into the API payload, these values shape the system prompt the agent is given.
 */
@JsonModel
public record PromptConfiguration(
        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Instructions for task lists and planning. `auto` (default) chooses guidance based on the provider's base URL, "
                                + "falling back to OpenAI-style guidance if the family is unknown. A custom nonempty value is appended verbatim; "
                                + "blank or `false` omits this extra guidance.")
        String todo) {}
