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
package io.yupiik.ia.agent.core.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.shell.SubagentOutputMode;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CommandSubagentOutputBindingTest {
    @Test
    void defaultsRemainSeparateDespiteTheGlobalActivityOption() {
        try (final var container = container(Map.of("yca.subagents.activity.visibleAgents", "all"));
                final var cli = container.lookup(CliCommand.CliConf.class);
                final var run = container.lookup(RunCommand.RunConf.class)) {
            assertEquals("separate", cli.instance().subagentOutput());
            assertEquals("separate", run.instance().subagentOutput());
        }
        assertEquals(
                "separate",
                new CliCommand.CliConf("", "", "", false, false, "compact", false, "hidden", false).subagentOutput());
    }

    @Test
    void eachCommandBindsItsOwnModeIndependently() {
        try (final var container = container(Map.of(
                        "cli.subagent-output",
                        "grouped",
                        "run.subagent-output",
                        "separate",
                        "yca.subagents.activity.visibleAgents",
                        "none"));
                final var cli = container.lookup(CliCommand.CliConf.class);
                final var run = container.lookup(RunCommand.RunConf.class)) {
            assertEquals("grouped", cli.instance().subagentOutput());
            assertEquals("separate", run.instance().subagentOutput());
        }
        try (final var container = container(Map.of("run.subagent-output", "grouped"));
                final var cli = container.lookup(CliCommand.CliConf.class);
                final var run = container.lookup(RunCommand.RunConf.class)) {
            assertEquals("separate", cli.instance().subagentOutput());
            assertEquals("grouped", run.instance().subagentOutput());
        }
        try (final var container = container(Map.of("cli.subagent-output", "inline", "run.subagent-output", "inline"));
                final var cli = container.lookup(CliCommand.CliConf.class);
                final var run = container.lookup(RunCommand.RunConf.class)) {
            assertEquals(
                    SubagentOutputMode.INLINE,
                    SubagentOutputMode.parse(cli.instance().subagentOutput()));
            assertEquals(
                    SubagentOutputMode.INLINE,
                    SubagentOutputMode.parse(run.instance().subagentOutput()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "all", "none", "GROUPED", "typo"})
    void unknownModesFailExplicitlyForBothCommands(final String mode) {
        final var error = assertThrows(IllegalArgumentException.class, () -> SubagentOutputMode.parse(mode));
        assertTrue(error.getMessage().contains("--subagent-output"));
        assertTrue(error.getMessage().contains("separate|grouped|inline"));
        for (final var command : new String[] {"cli", "run"}) {
            try (final var container = container(Map.of(command + ".subagent-output", mode))) {
                final Class<?> type = "cli".equals(command) ? CliCommand.CliConf.class : RunCommand.RunConf.class;
                final var failure = assertThrows(RuntimeException.class, () -> {
                    try (final var ignored = container.lookup(type)) {
                        // Configuration validation must fail before a command or runtime starts.
                        ignored.instance();
                    }
                });
                Throwable cause = failure;
                while (cause.getCause() != null) {
                    cause = cause.getCause();
                }
                assertTrue(cause.getMessage().contains("Invalid --subagent-output"), cause.toString());
            }
        }
    }

    private RuntimeContainer container(final Map<String, String> values) {
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, Configuration.class, () -> key -> Optional.ofNullable(values.get(key))))
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                || bean.type() == CliCommand.CliConf.class
                                || bean.type() == RunCommand.RunConf.class;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
    }
}
