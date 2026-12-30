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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.acp.AcpDelegate;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.AgentProvider;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.AgentConfiguration;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ShellSession;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AcpShellTest {
    @TempDir
    Path cwd;

    @Test
    void completionKeepsLocalAndRemoteCommandsSeparate() {
        final var engine = new CompletionEngine(
                () -> List.of("/model", "/provider", "/permission-remove", "/skill"),
                _ -> ArgCompletion.options("native-argument"),
                new ArgCompletion.Env() {
                    @Override
                    public boolean acpSelected() {
                        return true;
                    }

                    @Override
                    public List<String> remoteCommands() {
                        return List.of("//model", "//review");
                    }
                });
        assertEquals(List.of("/model"), engine.suggest("/mod", 4).items());
        final var remote = engine.suggest("//modx arg", 5);
        assertEquals(List.of("//model"), remote.items());
        assertEquals(6, remote.replaceEnd());
        assertTrue(engine.suggest("//model @draft", 14).empty());
        assertEquals(List.of("//review"), engine.suggest("  //rev", 7).items());
        assertEquals(2, engine.suggest("  //rev", 7).replaceStart());
        assertEquals(List.of("/skill"), engine.suggest("/sk", 3).items());
        assertTrue(engine.suggest("/permission-", 12).empty());
        assertTrue(engine.suggest("/permission-remove ", 19).empty());
    }

    @Test
    void providerControlsAreGuardedAndUnadvertisedRemoteCommandsNeverSend() {
        final var shell = new Transcript();
        final var env = env(shell, null);
        final var registry = new SlashRegistry(List.of(() -> List.of(
                SlashCommand.of(new SlashCommandSpec("/model", null, "model", SlashGroup.CONFIG), (arg, ignored) -> {
                    throw new AssertionError("local model action ran for ACP");
                }))));
        assertEquals(
                ShellInputRouting.Decision.COMMAND,
                ShellInputRouting.resolve("/model", registry, env)
                        .toCompletableFuture()
                        .join());
        assertEquals(
                new ShellOutcome.Status("Managed by peer (ACP)"),
                registry.dispatch("/model", env).toCompletableFuture().join());
        for (final var text : List.of("//model ignored", "//server/share")) {
            assertEquals(
                    ShellInputRouting.Decision.CANCEL,
                    ShellInputRouting.resolve(text, registry, env)
                            .toCompletableFuture()
                            .join());
        }
        assertEquals(
                List.of("Remote command not advertised: //model", "Remote command not advertised: //server/share"),
                shell.messages);
    }

    @Test
    void agentPreviewIsExplicitAndRestrictsProfiles() {
        final var shell = new Transcript();
        final var agents = new AgentProvider() {
            @Override
            public Map<String, List<String>> warnings(final Path root) {
                assertEquals(cwd, root);
                return Map.of("restricted", List.of("ignored unknown tool: typo"));
            }

            @Override
            public List<AgentConfiguration> agents() {
                return List.of(
                        new AgentConfiguration("reviewer", "Review plain text."),
                        new AgentConfiguration("restricted", "Do not share this", List.of("read")));
            }
        };
        final var registry = new SlashRegistry(List.of(new ConfigCommands(null, null, null, agents, null, null, null)));
        final var optionsSeen = new ArrayList<List<String>>();
        final var env = env(shell, new ShellIO() {

            public CompletionStage<Boolean> confirm(final String prompt) {
                throw new AssertionError("expected a picker");
            }

            public ApprovalGate approvalGate() {
                throw new AssertionError("expected a picker");
            }

            public FeedbackGate feedbackGate() {
                throw new AssertionError("expected a picker");
            }

            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                throw new AssertionError("expected a picker");
            }

            @Override
            public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
                assertTrue(shell.messages.getLast().contains("Review plain text."));
                assertTrue(shell.messages.getLast().contains("local agent reviewer -> peer [ACP]"));
                optionsSeen.add(options);
                return CompletableFuture.completedStage(Optional.of("Cancel"));
            }
        });
        assertEquals(
                new ShellOutcome.Status("Instruction inclusion cancelled"),
                registry.dispatch("/agent reviewer", env).toCompletableFuture().join());
        assertEquals(List.of(List.of("Cancel", "Include on next ordinary prompt")), optionsSeen);
        assertInstanceOf(
                ShellOutcome.Error.class,
                registry.dispatch("/agent restricted", env)
                        .toCompletableFuture()
                        .join());
        assertTrue(shell.messages.contains("Agent restricted: ignored unknown tool: typo"));
        assertFalse(shell.messages.stream().anyMatch(text -> text.contains("Do not share this")));
    }

    private ShellEnv env(final Transcript frontend, final ShellIO io) {
        final var runtime = new SessionRuntime(
                null,
                new PermissionService(null, cwd),
                null,
                null,
                null,
                null,
                null,
                null,
                cwd,
                new DisabledSandbox(cwd));
        assertTrue(runtime.selectAcpProvider(
                "peer",
                () -> new AcpDelegate(
                        new AcpClientConfiguration("peer", List.of("/unused"), null),
                        null,
                        new FileSessionStore(null, null, null),
                        runtime),
                () -> false));
        return new ShellEnv(
                frontend, io, new ShellSession().sessionId("session").runtime(runtime), null);
    }

    private static final class Transcript implements ShellFrontend {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void status(final String message) {
            messages.add(message);
        }

        @Override
        public void notice(final AgentEvent.Notice.Level level, final String message) {
            messages.add(message);
        }

        @Override
        public void transcript(final String markdown) {
            messages.add(markdown);
        }

        @Override
        public void error(final String message) {
            messages.add(message);
        }

        @Override
        public void showThinking(final boolean value) {}

        @Override
        public void showToolOutput(final ToolOutputVisibility value) {}
    }
}
