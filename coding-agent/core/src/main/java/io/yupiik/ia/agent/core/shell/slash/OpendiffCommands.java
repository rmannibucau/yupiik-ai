/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.OpendiffConfiguration;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.opendiff.LocalDiff;
import io.yupiik.ia.agent.core.shell.opendiff.OpendiffRenderer;
import io.yupiik.ia.agent.core.shell.opendiff.SessionPreview;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Explicitly contributed by HTML-capable frontends, never to the process-wide/headless catalog. */
public final class OpendiffCommands implements SlashCommandSet {
    private final CodingAgentConfiguration configuration;
    private final JsonMapper mapper;
    private final SessionStore store;
    private final OpendiffConfiguration settings;

    public OpendiffCommands(
            final CodingAgentConfiguration configuration, final JsonMapper mapper, final SessionStore store) {
        this.configuration = configuration;
        this.mapper = mapper;
        this.store = store;
        this.settings = configuration != null
                        && configuration.slashcommands() != null
                        && configuration.slashcommands().opendiff() != null
                ? configuration.slashcommands().opendiff()
                : new OpendiffConfiguration(null, null, null, null, null, 0);
    }

    @Override
    public List<SlashCommand> commands() {
        return List.of(SlashCommand.of(
                new SlashCommandSpec(
                        "/opendiff",
                        "[browser=true|false] [path=<output.html>] [gitpath=<literal path>]",
                        "review unstaged Git changes without staging; path exports HTML, gitpath filters files",
                        SlashGroup.INSPECT),
                this::complete,
                SlashAction.sync(this::open)));
    }

    private ArgCompletion.Result complete(final String arg, final String token, final ArgCompletion.Env env) {
        for (final var prefix : List.of("path=", "gitpath=")) {
            if (token.startsWith(prefix)) {
                return ArgCompletion.Result.of(
                        "path",
                        env.paths(token.substring(prefix.length())).stream()
                                .map(path -> prefix + quote(path))
                                .toList());
            }
        }
        return ArgCompletion.fuzzyResult(
                "option", List.of("browser=true", "browser=false", "path=", "gitpath="), token);
    }

    private String quote(final String path) {
        return path.chars().anyMatch(Character::isWhitespace)
                ? "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
                : path;
    }

    private ShellOutcome open(final String arg, final ShellEnv env) {
        try {
            final var options = options(arg == null ? "" : arg);
            if (!env.frontend().supportsHtmlPreview()) {
                return ShellOutcome.error("This frontend does not support /opendiff");
            }
            final var session = env.session();
            if (session == null || session.sessionId() == null) {
                return ShellOutcome.error("/opendiff requires an active session");
            }
            final var id = session.sessionId();
            final var storedProject = session.runtime() == null ? store.projectDirOf(id) : null;
            final var project = session.runtime() != null
                    ? session.runtime().workdir()
                    : storedProject == null || storedProject.isBlank() ? null : Path.of(storedProject);
            if (project == null) {
                return ShellOutcome.error("/opendiff requires a session project directory");
            }
            final var explicit = options.containsKey("path");
            final var browser = !"false".equals(options.get("browser"));
            final var managed = SessionPreview.path(configuration, id);
            final var output = explicit
                    ? project.resolve(options.get("path")).toAbsolutePath().normalize()
                    : managed;
            if (explicit && (sessionOwned(output, managed) || Files.exists(output, LinkOption.NOFOLLOW_LINKS))) {
                return ShellOutcome.error("Output already exists or is session-owned: " + output);
            }
            final var capture = new LocalDiff().capture(project, options.get("gitpath"), settings.maxDiffBytes());
            if (browser || explicit) {
                final var html = new OpendiffRenderer(settings, mapper)
                        .render(
                                capture.raw(),
                                capture.branch(),
                                capture.untracked(),
                                capture.status(),
                                id,
                                store.summary(id));
                if (!explicit) {
                    Files.createDirectories(output.getParent());
                }
                Files.writeString(
                        output,
                        html,
                        StandardOpenOption.WRITE,
                        explicit ? StandardOpenOption.CREATE_NEW : StandardOpenOption.CREATE,
                        explicit ? StandardOpenOption.WRITE : StandardOpenOption.TRUNCATE_EXISTING,
                        LinkOption.NOFOLLOW_LINKS);
                if (browser) {
                    env.frontend().renderHtmlPreview(output, html);
                }
            }
            if (!browser) {
                // Indent Git text as a Markdown code block; file contents cannot terminate its fence.
                final var text = "Git status (includes staged/untracked metadata):\n" + capture.status()
                        + "\nUnstaged diff (staged and untracked contents excluded):\n" + capture.raw();
                return ShellOutcome.transcript(
                        text.lines().map(line -> "    " + line).collect(java.util.stream.Collectors.joining("\n"))
                                + (explicit ? "\n\nHTML written to " + output : ""));
            }
            return ShellOutcome.status("Diff preview written to " + output + " (browser opening is best effort)");
        } catch (final IOException | IllegalArgumentException e) {
            return ShellOutcome.error("/opendiff failed: " + e.getMessage());
        }
    }

    private boolean sessionOwned(final Path output, final Path managed) throws IOException {
        final var sessions = managed.getParent().getParent();
        var ancestor = output.getParent();
        while (!Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        final var actualOutput =
                ancestor.toRealPath().resolve(ancestor.relativize(output)).normalize();
        final var actualSessions = Files.exists(sessions) ? sessions.toRealPath() : sessions;
        return actualOutput.startsWith(actualSessions);
    }

    private HashMap<String, String> options(final String arg) {
        final var values = new HashMap<String, String>();
        for (final var token : tokens(arg)) {
            final var separator = token.indexOf('=');
            if (separator <= 0 || separator == token.length() - 1) {
                throw new IllegalArgumentException(
                        "Expected browser=true|false, path=<output.html> or gitpath=<literal path>");
            }
            final var key = token.substring(0, separator);
            final var value = token.substring(separator + 1);
            if (!List.of("browser", "path", "gitpath").contains(key) || values.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Unknown or duplicate option: " + key);
            }
            if ("browser".equals(key) && !List.of("true", "false").contains(value)) {
                throw new IllegalArgumentException("browser must be true or false");
            }
        }
        return values;
    }

    private List<String> tokens(final String arg) {
        final var tokens = new ArrayList<String>();
        final var token = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < arg.length(); i++) {
            final var ch = arg.charAt(i);
            if (ch == '\\' && i + 1 < arg.length() && (arg.charAt(i + 1) == '"' || arg.charAt(i + 1) == '\\')) {
                token.append(arg.charAt(++i));
            } else if (ch == quote) {
                quote = 0;
            } else if (quote == 0 && (ch == '"' || ch == '\'')) {
                quote = ch;
            } else if (quote == 0 && Character.isWhitespace(ch)) {
                if (!token.isEmpty()) {
                    tokens.add(token.toString());
                    token.setLength(0);
                }
            } else {
                token.append(ch);
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("Unclosed quote");
        }
        if (!token.isEmpty()) {
            tokens.add(token.toString());
        }
        return tokens;
    }
}
