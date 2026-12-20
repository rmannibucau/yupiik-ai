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
package io.yupiik.ia.agent.tui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.slash.ArgCompletion;
import io.yupiik.ia.agent.core.shell.slash.SlashAction;
import io.yupiik.ia.agent.core.shell.slash.SlashCommand;
import io.yupiik.ia.agent.core.shell.slash.SlashCommandSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * TUI-contributed slash commands: the TUI-only theme switch and the TUI key
 * cheatsheet. Registered into the shared {@link SlashRegistry} like any other
 * {@link SlashCommandSet} bean.
 */
@ApplicationScoped
@Order(1900)
public class TuiSlashCommands implements SlashCommandSet {
    private static final String SHORTCUTS = KeymapCatalog.markdown();

    private final TabManager tabManager;
    private final Optional<TuiUiContribution> contribution;
    private final List<TuiUiContribution.Page> pages;

    /** Implemented by the TUI command once the widget stack is up. */
    public interface ThemeSwitcher {
        ShellOutcome switchTheme(String arg);
    }

    /** Implemented by the TUI command: opens the subagents overlay (list or one subagent detail). */
    public interface SubagentViewer {
        ShellOutcome open(String arg);
    }

    private volatile ThemeSwitcher themeSwitcher;
    private volatile SubagentViewer subagentViewer;
    private volatile SubagentViewer subagentOutput;

    public TuiSlashCommands(final TabManager tabManager, final Optional<TuiUiContribution> contribution) {
        this.tabManager = tabManager;
        this.contribution = contribution;
        this.pages = contribution.map(it -> List.copyOf(it.pages())).orElseGet(List::of);
        if (pages.stream().map(TuiUiContribution.Page::id).distinct().count() != pages.size()
                || pages.stream().map(TuiUiContribution.Page::label).distinct().count() != pages.size()) {
            throw new IllegalArgumentException("Duplicate management page");
        }
    }

    protected TuiSlashCommands() {
        this.tabManager = null;
        this.contribution = Optional.empty();
        this.pages = List.of();
    }

    public Optional<TuiUiContribution> contribution() {
        return contribution;
    }

    public void bind(final ThemeSwitcher switcher) {
        this.themeSwitcher = switcher;
    }

    public void bindSubagents(final SubagentViewer viewer) {
        this.subagentViewer = viewer;
    }

    public void bindSubagentOutput(final SubagentViewer control) {
        this.subagentOutput = control;
    }

    @Override
    public String title() {
        return "TUI commands";
    }

    @Override
    public List<SlashCommand> commands() {
        final var commands = new ArrayList<>(List.of(
                SlashCommand.of(
                        new SlashCommandSpec(
                                "/theme",
                                "(light|dark)",
                                "switch between light and dark themes (persisted)",
                                SlashGroup.CONFIG),
                        List.of("light", "dark"),
                        themeAction()),
                SlashCommand.of(
                        new SlashCommandSpec("/shortcuts", null, "show the keyboard shortcuts", SlashGroup.OTHER),
                        SlashAction.sync((arg, env) -> ShellOutcome.transcript("\n\n" + SHORTCUTS))),
                SlashCommand.of(
                        new SlashCommandSpec(
                                "/tabs",
                                "[index|last|+N|-N|+|-]",
                                "list open tabs, or switch to the tab at the given index",
                                SlashGroup.SESSION),
                        List.of("last", "+", "-"),
                        SlashAction.sync(this::tabsOutcome)),
                SlashCommand.of(
                        new SlashCommandSpec(
                                "/subagents",
                                "[id|name]",
                                "list the session subagents, or open the transcript of the given subagent",
                                SlashGroup.SESSION),
                        ArgCompletion.wholeArgument("subagent", ArgCompletion.Env::subagents),
                        SlashAction.sync(this::subagentsOutcome)),
                SlashCommand.of(
                        new SlashCommandSpec(
                                "/subagent-output",
                                "rolling|separate|inline|previous|next|pause|resume",
                                "show subagent output in rolling previews, only in /subagents, or in the main transcript; previous/next/pause/resume control previews",
                                SlashGroup.SESSION),
                        List.of("rolling", "separate", "inline", "previous", "next", "pause", "resume"),
                        SlashAction.sync((arg, env) -> {
                            final var control = subagentOutput;
                            return control == null
                                    ? ShellOutcome.status("subagent output panel is not available yet")
                                    : control.open(arg);
                        }))));
        if (!pages.isEmpty()) {
            commands.add(SlashCommand.of(
                    new SlashCommandSpec("/manage", "[page]", "open management views", SlashGroup.CONFIG),
                    pages.stream().map(TuiUiContribution.Page::id).toList(),
                    this::manage));
        }
        return List.copyOf(commands);
    }

    private CompletionStage<ShellOutcome> manage(final String arg, final ShellEnv env) {
        if (arg != null && !arg.isBlank()) {
            return pages.stream()
                    .filter(it -> it.id().equals(arg.strip()))
                    .findFirst()
                    .map(it -> it.action().open(env))
                    .orElseGet(() -> CompletableFuture.completedFuture(ShellOutcome.error("Unknown management page")));
        }
        return env.io()
                .pick(
                        contribution.orElseThrow().title(),
                        pages.stream().map(TuiUiContribution.Page::label).toList())
                .thenCompose(selected -> selected.flatMap(label -> pages.stream()
                                .filter(it -> it.label().equals(label))
                                .findFirst())
                        .map(it -> it.action().open(env))
                        .orElseGet(() -> CompletableFuture.completedFuture(ShellOutcome.none())));
    }

    private ShellOutcome subagentsOutcome(final String arg, final ShellEnv env) {
        final var viewer = subagentViewer;
        return viewer == null ? ShellOutcome.status("subagents overlay is not available yet") : viewer.open(arg);
    }

    private ShellOutcome tabsOutcome(final String arg, final ShellEnv env) {
        if (arg == null || arg.isBlank()) {
            tabManager.openList();
            return ShellOutcome.none();
        }
        final var index = tabManager.resolveIndex(arg);
        if (index < 0) {
            return ShellOutcome.status("usage: /tabs [index|last|+N|-N|+|-]");
        }
        tabManager.activate(index);
        return ShellOutcome.none();
    }

    private SlashAction themeAction() {
        return (arg, env) -> {
            final var switcher = themeSwitcher;
            return switcher == null
                    ? CompletableFuture.completedStage(ShellOutcome.status("theme is not available yet"))
                    : CompletableFuture.completedStage(switcher.switchTheme(arg));
        };
    }
}
