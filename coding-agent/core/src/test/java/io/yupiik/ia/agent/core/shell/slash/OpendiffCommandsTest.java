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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.ShellSession;
import io.yupiik.ia.agent.core.shell.ToolOutputVisibility;
import io.yupiik.ia.agent.core.shell.opendiff.SessionPreview;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
class OpendiffCommandsTest {
    @TempDir
    Path root;

    private Path project;
    private CodingAgentConfiguration configuration;
    private FileSessionStore store;
    private String id;
    private SlashRegistry registry;
    private RecordingFrontend frontend;
    private ShellEnv env;

    @BeforeEach
    void setup(final JsonMapper mapper) throws Exception {
        project = Files.createDirectory(root.resolve("project"));
        git("init", "-q");
        Files.writeString(project.resolve("sample.txt"), "old\n");
        git("add", "sample.txt");
        git("-c", "user.name=Test", "-c", "user.email=test@example.test", "commit", "-qm", "initial");
        Files.writeString(project.resolve("sample.txt"), "new\n");
        configuration = mapper.fromString(
                CodingAgentConfiguration.class,
                mapper.toString(Map.of("storageHome", root.resolve("storage").toString())));
        store = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        id = store.create();
        store.markProject(id, project.toString());
        registry = new SlashRegistry(List.of()).with(new OpendiffCommands(configuration, mapper, store));
        frontend = new RecordingFrontend();
        env = new ShellEnv(frontend, null, new ShellSession().sessionId(id), new ConversationTranscript());
    }

    @Test
    void transcriptOnlyDoesNotCreatePreview() {
        final var result = assertInstanceOf(ShellOutcome.Transcript.class, dispatch("browser=false"));
        assertTrue(result.markdown().contains("+new"));
        assertTrue(result.markdown().contains(" M sample.txt"));
        assertFalse(Files.exists(SessionPreview.path(configuration, id)));
        assertTrue(frontend.opened.isEmpty());
    }

    @Test
    void sessionPreviewIsReplacedAndRemovedWithNextPrompt() throws Exception {
        final var preview = SessionPreview.path(configuration, id);
        assertInstanceOf(ShellOutcome.Status.class, dispatch(""));
        assertEquals(List.of(preview), frontend.opened);
        assertTrue(Files.readString(preview).contains("new"));
        Files.writeString(project.resolve("sample.txt"), "next\n");
        assertInstanceOf(ShellOutcome.Status.class, dispatch(""));
        assertTrue(Files.readString(preview).contains("next"));
        SessionPreview.onUserPrompt(configuration, id);
        assertFalse(Files.exists(preview));
        assertInstanceOf(ShellOutcome.Status.class, dispatch(""));
        store.delete(id);
        assertFalse(Files.exists(preview));
    }

    @Test
    void explicitExportIsNeverOverwrittenOrCleanedUp() throws Exception {
        final var result = dispatch("browser=false path=\"my review.html\" gitpath=sample.txt");
        assertInstanceOf(ShellOutcome.Transcript.class, result);
        final var exported = project.resolve("my review.html");
        final var html = Files.readString(exported);
        assertTrue(html.contains("sample.txt"));
        assertFalse(Files.exists(SessionPreview.path(configuration, id)));
        assertInstanceOf(ShellOutcome.Error.class, dispatch("path=\"my review.html\""));
        assertEquals(html, Files.readString(exported));
        SessionPreview.onUserPrompt(configuration, id);
        store.delete(id);
        assertEquals(html, Files.readString(exported));
        assertTrue(frontend.opened.isEmpty());
    }

    @Test
    void explicitExportAndBrowserUseSameHtml() throws Exception {
        assertInstanceOf(ShellOutcome.Status.class, dispatch("path=review.html"));
        assertEquals(List.of(project.resolve("review.html")), frontend.opened);
        assertEquals(Files.readString(frontend.opened.getFirst()), frontend.html);
        assertFalse(Files.exists(SessionPreview.path(configuration, id)));
    }

    @Test
    void explicitExportsCannotUseSessionOwnedDirectoriesOrSymlinkAliases() throws Exception {
        final var managed = SessionPreview.path(configuration, id);
        assertInstanceOf(ShellOutcome.Error.class, dispatch("path=" + managed));
        assertInstanceOf(ShellOutcome.Error.class, dispatch("path=" + managed.resolveSibling("export.html")));
        Files.createSymbolicLink(project.resolve("session-alias"), managed.getParent());
        assertInstanceOf(ShellOutcome.Error.class, dispatch("path=session-alias/export.html"));
        assertFalse(Files.exists(managed.resolveSibling("export.html")));
    }

    @Test
    void rejectsMalformedOptionsBeforeCaptureOrWriting() {
        for (final var arg : List.of(
                "browser=maybe",
                "browser=true browser=false",
                "path=one path=two",
                "gitpath=a gitpath=b",
                "unknown=true",
                "file.html",
                "path=",
                "gitpath=../outside",
                "path=\"unclosed")) {
            assertInstanceOf(ShellOutcome.Error.class, dispatch(arg), arg);
        }
        assertTrue(frontend.opened.isEmpty());
        assertFalse(Files.exists(SessionPreview.path(configuration, id)));
    }

    @Test
    void unsupportedCatalogHasNoCommandAndCompletionUsesOptionPrefixes(final JsonMapper mapper) {
        final var unsupported = new SlashRegistry(List.of());
        assertTrue(unsupported.find("opendiff").isEmpty());
        assertFalse(unsupported.helpMarkdown().contains("opendiff"));
        assertTrue(registry.find("opendiff").isPresent());
        final var completion = registry.completionFor("opendiff").complete("", "gitpath=s", new ArgCompletion.Env() {
            @Override
            public List<String> paths(final String token) {
                assertEquals("s", token);
                return List.of("sample.txt", "space name.txt");
            }
        });
        assertEquals(List.of("gitpath=sample.txt", "gitpath=\"space name.txt\""), completion.items());
    }

    private ShellOutcome dispatch(final String arg) {
        return registry.dispatch("/opendiff " + arg, env).toCompletableFuture().join();
    }

    private void git(final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        final var process = new ProcessBuilder(command)
                .directory(project.toFile())
                .redirectErrorStream(true)
                .start();
        final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    private static final class RecordingFrontend implements ShellFrontend {
        private final List<Path> opened = new ArrayList<>();
        private String html;

        @Override
        public boolean supportsHtmlPreview() {
            return true;
        }

        @Override
        public void renderHtmlPreview(final Path file, final String html) {
            opened.add(file);
            this.html = html;
        }

        @Override
        public void status(final String value) {}

        @Override
        public void notice(final AgentEvent.Notice.Level level, final String value) {}

        @Override
        public void transcript(final String value) {}

        @Override
        public void error(final String value) {}

        @Override
        public void showThinking(final boolean value) {}

        @Override
        public void showToolOutput(final ToolOutputVisibility value) {}
    }
}
