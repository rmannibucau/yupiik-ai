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

import io.yupiik.ia.agent.core.acp.AcpControls;
import io.yupiik.ia.agent.core.acp.AcpDelegate;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/** Presentation and input rules shared by interactive ACP shells. Makes no remote calls. */
public final class AcpShell {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern TERMINAL_CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n\\r\\t]]");
    private static final Pattern INLINE_CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Pattern MARKDOWN = Pattern.compile("[\\\\`*_{}\\[\\]<>!|&~]");
    private static final Pattern BACKTICKS = Pattern.compile("`+");
    private static final Set<String> NATIVE_CONTROLS = Set.of(
            "permissions",
            "permissions-show",
            "permissions-add",
            "permission-remove",
            "mcp",
            "memory",
            "secrets",
            "compact",
            "prune",
            "btw",
            "codex",
            "tools",
            "editplan");
    private static final String INCLUDE = "Include on next ordinary prompt";

    private AcpShell() {}

    public static boolean selected(final SessionRuntime runtime) {
        return runtime != null && runtime.acpSelected();
    }

    public static String providerLabel(final SessionRuntime runtime) {
        return runtime == null ? "default" : runtime.effectiveProviderId() + (runtime.acpSelected() ? " [ACP]" : "");
    }

    public static String managed(final SessionRuntime runtime) {
        return "Managed by " + runtime.effectiveProviderId() + " (ACP)";
    }

    public static String blockedControl(final SessionRuntime runtime, final String command) {
        return selected(runtime) && nativeControl(command) ? managed(runtime) : null;
    }

    static boolean nativeControl(final String command) {
        return NATIVE_CONTROLS.contains(command.toLowerCase(Locale.ROOT));
    }

    static boolean discoverable(final String command, final boolean acp) {
        return acp ? !nativeControl(command) : !"skill".equalsIgnoreCase(command);
    }

    static String category(final String command) {
        return switch (command) {
            case "mode", "model" -> command;
            case "variant" -> "thought_level";
            default -> null;
        };
    }

    private static List<AcpControls.Option> options(final AcpControls controls, final String category) {
        return controls.options().stream()
                .filter(option -> category.equals(option.category()))
                .toList();
    }

    static ArgCompletion.Result completeControl(
            final String command, final String arg, final String token, final ArgCompletion.Env env) {
        final var category = category(command);
        final var options = options(env.acpControls(), category);
        return options.size() == 1 && (arg == null || arg.isBlank())
                ? completeChoices(options.getFirst(), token)
                : ArgCompletion.Result.of(category, List.of());
    }

    static ArgCompletion.Result completeChoices(final AcpControls.Option option, final String token) {
        return ArgCompletion.fuzzyResult(
                "ACP value",
                option.choices().stream()
                        .map(AcpControls.Choice::id)
                        .filter(AcpShell::safeId)
                        .toList(),
                token);
    }

    static boolean safeId(final String id) {
        return id != null && !id.isBlank() && !INLINE_CONTROL.matcher(id).find();
    }

    static ShellOutcome categoryControl(
            final ShellEnv env, final SessionRuntime runtime, final String category, final String value) {
        final var delegate = runtime.acpDelegate();
        final var options = delegate == null ? List.<AcpControls.Option>of() : options(delegate.controls(), category);
        if (options.isEmpty()) {
            return ShellOutcome.status(managed(runtime));
        }
        if (value.isBlank()) {
            return describe(runtime, options);
        }
        if (options.size() != 1) {
            return ShellOutcome.error("Multiple ACP options have this category. Use /acp config <option> <value>.");
        }
        return setOption(env, runtime, delegate, options.getFirst().id(), value);
    }

    static ShellOutcome config(final ShellEnv env, final String args) {
        final var runtime =
                env == null || env.session() == null ? null : env.session().runtime();
        final var delegate = runtime == null ? null : runtime.acpDelegate();
        if (delegate == null) {
            return ShellOutcome.error("Select an ACP provider first.");
        }
        final var options = delegate.controls().options();
        if (args.isBlank()) {
            return options.isEmpty()
                    ? ShellOutcome.status("No ACP options advertised. A prompt establishes the ACP session.")
                    : describe(runtime, options);
        }
        final var option = options.stream()
                .filter(candidate -> args.equals(candidate.id()) || hasValue(args, candidate.id()))
                .max(Comparator.comparingInt(candidate -> candidate.id().length()));
        if (option.isEmpty()) {
            return ShellOutcome.error("Unknown ACP option. Use /acp config to list advertised options.");
        }
        final var id = option.get().id();
        return args.equals(id)
                ? describe(runtime, List.of(option.get()))
                : setOption(
                        env, runtime, delegate, id, args.substring(id.length()).stripLeading());
    }

    static boolean hasValue(final String args, final String id) {
        return args.length() > id.length() && args.startsWith(id) && Character.isWhitespace(args.charAt(id.length()));
    }

    private static ShellOutcome setOption(
            final ShellEnv env,
            final SessionRuntime runtime,
            final AcpDelegate delegate,
            final String id,
            final String value) {
        if (env.session().busy() || env.session().runtime() != runtime) {
            return ShellOutcome.error(
                    "ACP options cannot be changed while a turn is pending or the session has changed.");
        }
        try {
            runtime.setAcpOption(delegate, id, value);
            return ShellOutcome.status("ACP option updated. Use /acp config to see the current options.");
        } catch (final RuntimeException failure) {
            return ShellOutcome.error("Could not change ACP option: " + display(runtime, failure.getMessage()));
        }
    }

    private static ShellOutcome describe(final SessionRuntime runtime, final List<AcpControls.Option> options) {
        final var text = new StringBuilder("## ACP options\n\n");
        for (final var option : options) {
            text.append("- **")
                    .append(markdown(runtime, option.name()))
                    .append("** (")
                    .append(markdown(runtime, option.id()))
                    .append("): ")
                    .append(markdown(runtime, option.value()))
                    .append('\n');
            for (final var choice : option.choices()) {
                text.append("  - ")
                        .append(markdown(runtime, choice.id()))
                        .append(": ")
                        .append(markdown(runtime, choice.name()))
                        .append('\n');
            }
        }
        return ShellOutcome.transcript(text.toString());
    }

    /** A peer label for display only. Do not infer native modes or fall back to parked settings. */
    public static String controlLabel(final SessionRuntime runtime, final AcpControls controls, final String category) {
        final var options = options(controls, category);
        if (options.size() != 1) {
            return null;
        }
        final var option = options.getFirst();
        if (option.value() == null || option.value().isBlank()) {
            return null;
        }
        final var name = option.choices().stream()
                .filter(choice -> option.value().equals(choice.id()))
                .map(AcpControls.Choice::name)
                .filter(Objects::nonNull)
                .filter(label -> !label.isBlank())
                .findFirst()
                .orElse(option.value());
        return display(runtime, name);
    }

    private static String display(final SessionRuntime runtime, final String value) {
        return value == null
                ? "(unknown)"
                : INLINE_CONTROL
                        .matcher(runtime.redactForDisplay(value, runtime.sessionId()))
                        .replaceAll("?");
    }

    private static String markdown(final SessionRuntime runtime, final String value) {
        return MARKDOWN.matcher(display(runtime, value)).replaceAll("\\\\$0");
    }

    public static List<String> remoteCommands(final SessionRuntime runtime) {
        final var delegate = runtime == null ? null : runtime.acpDelegate();
        return delegate == null
                ? List.of()
                : delegate.commands().stream().sorted().map(name -> "//" + name).toList();
    }

    /** Only an active ACP provider interprets {@code //} input as a remote command. */
    public static String remoteCommandError(final SessionRuntime runtime, final String text) {
        if (!selected(runtime) || text == null) {
            return null;
        }
        final var value = text.stripLeading();
        if (!value.startsWith("//")) {
            return null;
        }
        final var token = WHITESPACE.split(value, 2)[0];
        return remoteCommands(runtime).contains(token) ? null : "Remote command not advertised: " + token;
    }

    static CompletionStage<ShellOutcome> preview(
            final ShellEnv env, final AcpDelegate delegate, final String source, final String text) {
        final var session = env.session();
        final var runtime = session.runtime();
        if (session.busy() || runtime.acpDelegate() != delegate) {
            return done(ShellOutcome.error(
                    "Instructions cannot be changed while a turn is pending or the provider has changed"));
        }
        delegate.instructions(null);
        if (text == null || text.isBlank()) {
            return done(ShellOutcome.error("No instructions available for " + source));
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > 64 * 1024) {
            return done(ShellOutcome.error("Instructions exceed 64 KiB after expansion"));
        }
        if (TERMINAL_CONTROL.matcher(text).find()
                || !text.equals(runtime.redactForDisplay(text, session.sessionId()))) {
            return done(
                    ShellOutcome.error("Instructions contain terminal controls or detected secrets; nothing staged"));
        }
        final var fence = "`"
                .repeat(Math.max(
                        3,
                        BACKTICKS
                                .matcher(text)
                                .results()
                                .mapToInt(match -> match.end() - match.start() + 1)
                                .max()
                                .orElse(3)));
        env.frontend()
                .transcript("Instructions only: " + source + " -> " + providerLabel(runtime)
                        + "\n\nNo model, tool restrictions or subagent rights are transferred.\n\n"
                        + fence + "text\n" + text + "\n" + fence);
        return env.io()
                .pick("Stage these instructions for " + providerLabel(runtime) + "?", List.of("Cancel", INCLUDE))
                .thenApply(choice -> {
                    if (choice.filter(INCLUDE::equals).isEmpty()) {
                        return ShellOutcome.status("Instruction inclusion cancelled");
                    }
                    if (session.busy() || session.runtime() != runtime || runtime.acpDelegate() != delegate) {
                        return ShellOutcome.error("Provider or turn changed; instructions not staged");
                    }
                    delegate.instructions(text);
                    return ShellOutcome.status(
                            "Instructions only: staged for the next ordinary prompt to " + providerLabel(runtime));
                });
    }

    static CompletionStage<ShellOutcome> done(final ShellOutcome outcome) {
        return CompletableFuture.completedStage(outcome);
    }
}
