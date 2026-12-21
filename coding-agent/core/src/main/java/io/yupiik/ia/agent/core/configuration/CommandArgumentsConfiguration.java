/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@JsonModel
public record CommandArgumentsConfiguration(
        @Property(documentation = "Exact option tokens that take no value.")
        List<String> flags,

        @Property(documentation = "Exact option tokens that consume one literal value.")
        List<String> valueOptions,

        @Property(
                defaultValue = "false",
                documentation = "Evaluate the remaining tokens as a delegated command instead of operands.")
        boolean delegate) {
    public CommandArgumentsConfiguration {
        flags = flags == null ? List.of() : List.copyOf(flags);
        valueOptions = valueOptions == null ? List.of() : List.copyOf(valueOptions);
        final var values = valueOptions;
        if (flags.stream().anyMatch(option -> !validOption(option) || values.contains(option))
                || valueOptions.stream().anyMatch(option -> !validOption(option))) {
            throw new IllegalArgumentException("Argument options must be exact, disjoint option tokens other than --");
        }
    }

    private static boolean validOption(final String option) {
        return option.length() > 1
                && option.startsWith("-")
                && !option.equals("--")
                && !option.contains("=")
                && option.chars().noneMatch(Character::isWhitespace);
    }
}
