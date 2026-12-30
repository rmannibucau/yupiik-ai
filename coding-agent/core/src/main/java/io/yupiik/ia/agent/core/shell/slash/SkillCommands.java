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
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.acp.AcpDelegate;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.logging.Logger;

@ApplicationScoped
public class SkillCommands implements SlashCommandSet {
    private static final Logger LOGGER = Logger.getLogger(SkillCommands.class.getName());

    private final SkillLocator skills;
    private final CodingAgentConfiguration configuration;

    public SkillCommands(final SkillLocator skills, final CodingAgentConfiguration configuration) {
        this.skills = skills;
        this.configuration = configuration;
    }

    @Override
    public List<SlashCommand> commands() {
        return List.of(SlashCommand.of(
                new SlashCommandSpec(
                        "/skill", "[name]", "pick a skill or preview its instructions by name", SlashGroup.INSPECT),
                ArgCompletion.wholeArgument("skill", this::skillNames),
                this::skill));
    }

    private boolean enabled() {
        return configuration.skills() != null && configuration.skills().enabled();
    }

    private List<String> skillNames(final ArgCompletion.Env env) {
        final var scope = env.skillScope();
        if (!enabled() || scope == null) {
            return List.of();
        }
        try {
            return skills.skillNames(configuration, scope.workdir(), scope.sessionId());
        } catch (final UncheckedIOException | IllegalArgumentException e) {
            LOGGER.finest(() -> "Error when listing skills: " + e.getMessage());
            return List.of();
        }
    }

    private CompletionStage<ShellOutcome> skill(final String name, final ShellEnv env) {
        if (!enabled()) {
            return AcpShell.done(ShellOutcome.status("Skills are disabled."));
        }
        final var session = env.session();
        final var runtime = session.runtime();
        final var delegate = runtime.acpDelegate();
        if (delegate != null) {
            if (session.busy()) {
                return AcpShell.done(ShellOutcome.error("Cannot change instructions while a turn is pending"));
            }
            delegate.instructions(null);
        }
        final List<String> names;
        try {
            names = skills.skillNames(configuration, runtime.workdir(), session.sessionId());
        } catch (final UncheckedIOException | IllegalArgumentException e) {
            return AcpShell.done(ShellOutcome.error("Cannot list skills"));
        }
        if (!name.isBlank()) {
            return names.contains(name)
                    ? load(name, env, delegate)
                    : AcpShell.done(ShellOutcome.error("Skill not found: " + name));
        }
        if (names.isEmpty()) {
            return AcpShell.done(ShellOutcome.status("No skills available for this working directory"));
        }
        return env.io().pick("Select a skill", names).thenCompose(selection -> {
            if (selection.filter(names::contains).isEmpty()) {
                return AcpShell.done(ShellOutcome.status("Skill picker cancelled"));
            }
            if (session.runtime() != runtime || runtime.acpDelegate() != delegate) {
                return AcpShell.done(ShellOutcome.error("Session changed; reopen the skill picker"));
            }
            return load(selection.get(), env, delegate);
        });
    }

    private CompletionStage<ShellOutcome> load(final String name, final ShellEnv env, final AcpDelegate delegate) {
        final var session = env.session();
        try {
            final var content =
                    skills.skill(configuration, name, session.runtime().workdir(), session.sessionId());
            if (content == null) {
                return AcpShell.done(ShellOutcome.error("Skill not found: " + name));
            }
            return delegate == null
                    ? AcpShell.done(ShellOutcome.transcript(SlashRegistry.fence(content, "text")))
                    : AcpShell.preview(env, delegate, "skill " + name, content);
        } catch (final IOException | UncheckedIOException | IllegalArgumentException e) {
            return AcpShell.done(ShellOutcome.error("Cannot read skill: " + name));
        }
    }
}
