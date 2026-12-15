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
 * Per-provider kept-tail / verbatim-recent-segment override. Every field is nullable: a value below
 * zero (the default) inherits the global {@link TailConfiguration} value of the
 * {@link CompactionConfiguration}. See {@link TailConfiguration} for the field meaning.
 */
@JsonModel
public record ProviderTailConfiguration(
        @Property(
                defaultValue = "-1",
                documentation =
                        "Token budget for recent turns that compaction keeps as written. Use 0 to calculate it from the usable"
                                + " window. Omit it or use a negative value to inherit yca.compaction.tail.budgetTokens.")
        Integer budgetTokens,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum characters kept from the beginning and end of tool arguments when preparing history for the"
                                + " summarizer. Use 0 to keep arguments in full. Omit it or use a negative value to inherit"
                                + " yca.compaction.tail.toolArgumentsCapChars.")
        Integer toolArgumentsCapChars,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum characters kept from the beginning and end of each recent message if the compacted history still"
                                + " exceeds the context window. Omit it or use a negative value to inherit"
                                + " yca.compaction.tail.overflowSpliceChars.")
        Integer overflowSpliceChars) {}
