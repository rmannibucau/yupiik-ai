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
package io.yupiik.ia.agent.core.shell.opendiff;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalDiffTest {
    private static final int LIMIT = 1_000_000;

    @TempDir
    private Path project;

    @Test
    void capturesOnlyUnstagedDiffAndNeverChangesIndex() throws Exception {
        init();
        write("tracked.txt", "base\n");
        commit();
        write("tracked.txt", "staged\n");
        git("add", "tracked.txt");
        write("tracked.txt", "unstaged\n");
        write("new.txt", "untracked content\n");
        final var index = Files.readAllBytes(project.resolve(".git/index"));
        final var capture = capture(null);
        assertTrue(capture.raw().contains("-staged\n+unstaged"), capture.raw());
        assertFalse(capture.raw().contains("-base"), capture.raw());
        assertFalse(capture.raw().contains("untracked content"));
        assertEquals("MM tracked.txt\n?? new.txt\n", capture.status());
        assertEquals(List.of("new.txt"), capture.untracked());
        assertEquals("main", capture.branch());
        assertArrayEquals(index, Files.readAllBytes(project.resolve(".git/index")));
        assertFalse(Files.exists(project.resolve(".git/index.lock")));
    }

    @Test
    void ignoresPresentationConfigurationThatWouldBreakUnifiedParsing() throws Exception {
        init();
        write("tracked.txt", "first\n\nlast\n");
        commit();
        git("config", "diff.noprefix", "true");
        git("config", "diff.suppressBlankEmpty", "true");
        git("config", "diff.outputIndicatorNew", ">");
        git("config", "diff.outputIndicatorOld", "<");
        write("tracked.txt", "changed\n\nlast\n");
        final var capture = capture(null);
        assertTrue(capture.raw().contains("--- a/tracked.txt"), capture.raw());
        assertTrue(capture.raw().contains("+++ b/tracked.txt"), capture.raw());
        assertTrue(capture.raw().contains("-first\n+changed\n \n"), capture.raw());
    }

    @Test
    void stagedOnlyAndUntrackedHaveNoRawDiff() throws Exception {
        init();
        write("tracked", "base\n");
        commit();
        write("tracked", "staged\n");
        git("add", "tracked");
        write("directory/untracked\nwith\ttab", "not part of diff\n");
        final var capture = capture(null);
        assertEquals("", capture.raw());
        assertEquals("M  tracked\n?? \"directory/untracked\\nwith\\ttab\"\n", capture.status());
        assertEquals(List.of("directory/untracked\nwith\ttab"), capture.untracked());
    }

    @Test
    void consumesNulRenameSourceWithoutConfusingItWithAnotherEntry() throws Exception {
        init();
        write("old\nname", "base\n");
        commit();
        git("mv", "old\nname", "renamed\tfile");
        write("zzz", "untracked\n");
        final var capture = capture(null);
        assertEquals("R  \"old\\nname\" -> \"renamed\\tfile\"\n?? zzz\n", capture.status());
        assertEquals(List.of("zzz"), capture.untracked());
        assertEquals("", capture.raw());
    }

    @Test
    void consumesNulCopySource() throws Exception {
        init();
        write("original", "base\n");
        commit();
        git("config", "status.renames", "copies");
        write("copied", "base\n");
        write("original", "modified\n");
        git("add", "--all");
        write("zzz", "untracked\n");
        final var capture = capture(null);
        assertEquals("C  original -> copied\nM  original\n?? zzz\n", capture.status());
        assertEquals(List.of("zzz"), capture.untracked());
        assertEquals("", capture.raw());
    }

    @Test
    void doesNotAcquireOrModifyAnExistingIndexLock() throws Exception {
        init();
        write("tracked", "base\n");
        commit();
        write("tracked", "changed\n");
        final var lock = project.resolve(".git/index.lock");
        Files.writeString(lock, "owned by another Git operation");
        final var index = Files.readAllBytes(project.resolve(".git/index"));
        final var modified = Files.getLastModifiedTime(project.resolve(".git/index"));
        assertTrue(capture(null).raw().contains("+changed"));
        assertEquals("owned by another Git operation", Files.readString(lock));
        assertArrayEquals(index, Files.readAllBytes(project.resolve(".git/index")));
        assertEquals(modified, Files.getLastModifiedTime(project.resolve(".git/index")));
    }

    @Test
    void treatsMetacharactersAndGitMagicAsLiteralNames() throws Exception {
        init();
        final var names = List.of("a*.txt", "a[1].txt", ":(glob)*", "--output=oops", "space name", "plain.txt");
        for (final var name : names) {
            write(name, "base\n");
        }
        commit();
        for (final var name : names) {
            write(name, "changed " + name + "\n");
        }
        for (final var name : names) {
            final var capture = capture(name);
            assertEquals(" M " + name + "\n", capture.status());
            assertTrue(capture.raw().contains("+changed " + name), capture.raw());
            assertEquals(
                    1,
                    capture.raw()
                            .lines()
                            .filter(line -> line.startsWith("diff --git "))
                            .count());
        }
        assertFalse(Files.exists(project.resolve("oops")));
    }

    @Test
    void filtersDiffStatusAndUntrackedRelativeToProject() throws Exception {
        init();
        write("dir/tracked", "base\n");
        write("other", "base\n");
        commit();
        write("dir/tracked", "changed\n");
        write("other", "outside\n");
        write("dir/new", "untracked\n");
        write("new", "outside\n");
        final var capture = capture("dir/../dir");
        assertEquals(" M dir/tracked\n?? dir/new\n", capture.status());
        assertEquals(List.of("dir/new"), capture.untracked());
        assertFalse(capture.raw().contains("outside"));
        assertTrue(capture("missing").status().isEmpty());
        assertEquals(capture(null), capture("."));
        assertEquals(capture(null), capture(""));
        final var nested = new LocalDiff().capture(project.resolve("dir"), "tracked", LIMIT);
        assertTrue(nested.raw().contains("+changed"));
        assertFalse(nested.raw().contains("outside"));
        assertEquals(List.of(), nested.untracked());
    }

    @Test
    void rejectsAbsoluteAndEscapingPaths() throws Exception {
        init();
        for (final var path : List.of(project.toString(), "..", "dir/../../outside")) {
            assertThrows(IllegalArgumentException.class, () -> capture(path), path);
        }
        final var outside = Files.createTempDirectory(project.getParent(), "local-diff-outside-");
        try {
            Files.createSymbolicLink(project.resolve("escape"), outside);
            assertThrows(IllegalArgumentException.class, () -> capture("escape/missing"));
        } finally {
            Files.deleteIfExists(project.resolve("escape"));
            Files.delete(outside);
        }
    }

    @Test
    void handlesUnbornAndDetachedBranches() throws Exception {
        init();
        write("new", "untracked\n");
        final var unborn = capture(null);
        assertEquals("main", unborn.branch());
        assertEquals("", unborn.raw());
        assertEquals(List.of("new"), unborn.untracked());
        assertFalse(Files.exists(project.resolve(".git/index")));
        commit();
        git("checkout", "--detach", "HEAD");
        assertEquals("HEAD (detached)", capture(null).branch());
    }

    @Test
    void disablesExternalDiffAndTextconv() throws Exception {
        init();
        write("tracked", "base\n");
        write(".gitattributes", "tracked diff=custom\n");
        commit();
        git("config", "diff.external", "nonexistent-local-diff-external");
        git("config", "diff.custom.textconv", "nonexistent-local-diff-textconv");
        write("tracked", "changed\n");
        assertTrue(capture(null).raw().contains("-base\n+changed"));
    }

    @Test
    void failsClearlyOutsideRepository() {
        final var error = assertThrows(IllegalStateException.class, () -> capture(null));
        assertTrue(error.getMessage().contains("not a git repository"), error.getMessage());
    }

    @Test
    void boundsDiffWhileReadingAndLeavesIndexUsable() throws Exception {
        init();
        write("tracked", "base\n");
        commit();
        write("tracked", "a".repeat(2_000_000));
        final var index = Files.readAllBytes(project.resolve(".git/index"));
        final var error = assertThrows(IllegalStateException.class, () -> new LocalDiff().capture(project, null, 128));
        assertTrue(error.getMessage().contains("stdout exceeds 128 bytes"), error.getMessage());
        assertArrayEquals(index, Files.readAllBytes(project.resolve(".git/index")));
        write("tracked", "small\n");
        assertTrue(capture(null).raw().contains("+small"));
    }

    @Test
    void boundsStatusAndDiagnostics() throws Exception {
        final var diagnostics =
                assertThrows(IllegalStateException.class, () -> new LocalDiff().capture(project, null, 1));
        assertTrue(diagnostics.getMessage().contains("diagnostics exceeds 1 bytes"), diagnostics.getMessage());
        init();
        write("untracked-with-a-long-name", "new\n");
        final var status = assertThrows(IllegalStateException.class, () -> new LocalDiff().capture(project, null, 8));
        assertTrue(status.getMessage().contains("stdout exceeds 8 bytes"), status.getMessage());
    }

    @Test
    void rejectsInvalidLimits() {
        for (final int limit : new int[] {0, -1}) {
            assertThrows(IllegalArgumentException.class, () -> new LocalDiff().capture(project, null, limit));
        }
    }

    @Test
    void preservesInterruptionAndCanCaptureAgain() throws Exception {
        init();
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> capture(null));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals("", capture(null).raw());
    }

    private LocalDiff.Capture capture(final String path) {
        return new LocalDiff().capture(project, path, LIMIT);
    }

    private void init() throws Exception {
        git("init", "--initial-branch=main");
        git("config", "user.name", "Local Diff Test");
        git("config", "user.email", "local-diff@example.invalid");
        git("config", "commit.gpgsign", "false");
        git("config", "core.autocrlf", "false");
    }

    private void commit() throws Exception {
        git("add", "--all");
        git("commit", "--quiet", "-m", "fixture");
    }

    private void write(final String name, final String content) throws IOException {
        final var target = project.resolve(name);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }

    private String git(final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        final var builder =
                new ProcessBuilder(command).directory(project.toFile()).redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        final var process = builder.start();
        try {
            process.getOutputStream().close();
            final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
            return output;
        } finally {
            process.destroyForcibly();
            process.getInputStream().close();
        }
    }
}
