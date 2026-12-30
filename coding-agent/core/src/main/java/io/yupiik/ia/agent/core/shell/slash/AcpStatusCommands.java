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
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.acp.AcpClients;
import io.yupiik.ia.agent.core.acp.AcpControls;
import io.yupiik.ia.agent.core.acp.AcpProcessRegistry;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

@ApplicationScoped
public class AcpStatusCommands implements SlashCommandSet {
    private static final Pattern DISPLAY_CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final AcpClients clients;
    private final AcpProcessRegistry processes;
    private final PersistentContentSecrets secrets;

    public AcpStatusCommands(
            final AcpClients clients, final AcpProcessRegistry processes, final PersistentContentSecrets secrets) {
        this.clients = clients;
        this.processes = processes;
        this.secrets = secrets;
    }

    @Override
    public List<SlashCommand> commands() {
        return List.of(SlashCommand.of(
                new SlashCommandSpec(
                        "/acp",
                        "[id] | config [option [value]]",
                        "show ACP status or inspect and set peer options",
                        SlashGroup.CONFIG),
                new ArgCompletion() {
                    @Override
                    public boolean wholeArgument() {
                        return true;
                    }

                    @Override
                    public Result complete(final String arg, final String token, final Env env) {
                        return completeArgument(token == null ? "" : token, env);
                    }
                },
                SlashAction.sync((arg, env) -> {
                    final var parts = WHITESPACE.split(arg, 2);
                    if ("config".equals(parts[0])) {
                        return AcpShell.config(env, parts.length == 1 ? "" : parts[1]);
                    }
                    if ("status".equals(parts[0])
                            && parts.length == 2
                            && !clients.ids().contains(arg)) {
                        return status(parts[1]);
                    }
                    return status(arg);
                })));
    }

    private ArgCompletion.Result completeArgument(final String token, final ArgCompletion.Env env) {
        final var parts = WHITESPACE.split(token, 2);
        if ("config".equals(parts[0]) && parts.length == 2) {
            final var options = env.acpControls().options();
            final var args = parts[1];
            final var optionIds = ArgCompletion.fuzzyResult(
                    "ACP option",
                    options.stream()
                            .map(AcpControls.Option::id)
                            .filter(AcpShell::safeId)
                            .toList(),
                    args);
            if (!optionIds.empty()) {
                return prefixed("config ", optionIds);
            }
            return options.stream()
                    .filter(option -> AcpShell.safeId(option.id()) && AcpShell.hasValue(args, option.id()))
                    .max(Comparator.comparingInt(option -> option.id().length()))
                    .map(option -> prefixed(
                            "config " + option.id() + " ",
                            AcpShell.completeChoices(
                                    option, args.substring(option.id().length()).stripLeading())))
                    .orElseGet(() -> ArgCompletion.Result.of("ACP value", List.of()));
        }
        // The frontend's provider source is already filtered by its trust policy.
        final var allowed = env.providers();
        final var providers =
                new ArrayList<>(clients.ids().stream().filter(allowed::contains).toList());
        if (providers.remove("config")) {
            providers.add("status config");
        }
        if (env.acpSelected()) {
            providers.add("config");
        }
        return ArgCompletion.fuzzyResult("ACP provider or command", providers, token);
    }

    private ArgCompletion.Result prefixed(final String prefix, final ArgCompletion.Result result) {
        return ArgCompletion.Result.of(
                result.label(),
                result.items().stream().map(item -> prefix + item).toList());
    }

    private ShellOutcome status(final String id) {
        if (id.isEmpty()) {
            final var ids = clients.ids();
            if (ids.isEmpty()) {
                return ShellOutcome.transcript("No ACP providers configured.");
            }
            final var text = new StringBuilder("## ACP providers\n\n");
            for (final var provider : ids) {
                text.append("- `")
                        .append(provider)
                        .append("`: ")
                        .append(label(provider))
                        .append('\n');
            }
            return ShellOutcome.transcript(text.toString());
        }
        return clients.command(id)
                .map(argv -> ShellOutcome.transcript("## ACP provider `" + id + "`\n\nStatus: " + label(id)
                        + "\n\nCommand:\n\n    " + displayCommand(argv) + '\n'))
                .orElseGet(() -> ShellOutcome.error("Unknown ACP provider. Use /acp to list configured providers."));
    }

    private String displayCommand(final List<String> argv) {
        try {
            final var command = secrets.redact(String.join(" ", argv));
            return DISPLAY_CONTROLS.matcher(command).replaceAll("?");
        } catch (final RuntimeException ignored) {
            return "(redacted command unavailable)";
        }
    }

    private String label(final String id) {
        return switch (processes.status(id)) {
            case NOT_STARTED -> "not started";
            case STARTING -> "starting";
            case STARTED -> "started";
        };
    }
}
