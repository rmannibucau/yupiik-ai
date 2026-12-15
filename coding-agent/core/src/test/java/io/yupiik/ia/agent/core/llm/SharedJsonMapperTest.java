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
package io.yupiik.ia.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.ProviderBudgetConfiguration;
import io.yupiik.ia.agent.testing.JsonModels;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestJsonMapper.class)
public class SharedJsonMapperTest {
    @Test
    void selectedConfigurationExcludesToolCalls(
            @JsonModels(ProviderBudgetConfiguration.class) final JsonMapper mapper) {
        final var expected = new ProviderBudgetConfiguration("/trusted/budget", "account", "2");
        assertEquals(expected, mapper.fromString(ProviderBudgetConfiguration.class, mapper.toString(expected)));
        assertEquals(Map.of("value", "plain"), mapper.fromString(Map.class, "{\"value\":\"plain\"}"));
        assertThrows(RuntimeException.class, () -> mapper.fromString(ToolCall.class, "{}"));
    }

    @Test
    void selectedToolCallIncludesItsFunctionModel(
            @JsonModels({ToolCall.class, ToolCall.FunctionCall.class}) final JsonMapper mapper) {
        final var expected = new ToolCall("call-1", "function", new ToolCall.FunctionCall("read", "{}"), 0);
        assertEquals(expected, mapper.fromString(ToolCall.class, mapper.toString(expected)));
        assertThrows(RuntimeException.class, () -> mapper.fromString(ProviderBudgetConfiguration.class, "{}"));
    }

    @Test
    void defaultDiscoveryIncludesBothModels(final JsonMapper mapper) {
        final var budget = new ProviderBudgetConfiguration("/trusted/budget", "account", "2");
        final var call = new ToolCall("call-1", "function", new ToolCall.FunctionCall("read", "{}"), 0);
        assertEquals(budget, mapper.fromString(ProviderBudgetConfiguration.class, mapper.toString(budget)));
        assertEquals(call, mapper.fromString(ToolCall.class, mapper.toString(call)));
    }
}
