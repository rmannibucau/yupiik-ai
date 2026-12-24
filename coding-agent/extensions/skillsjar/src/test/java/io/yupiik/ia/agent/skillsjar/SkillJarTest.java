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
package io.yupiik.ia.agent.skillsjar;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.FrontmatterParser.ParsedSkill;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillJarTest {
    private static final String SELECTED = "skills/selected/SKILL.md";
    private final SkillJar archive = new SkillJar(
            new SkillsJarConfiguration(SkillsJarConfiguration.DEFAULT_MAX_ENTRY_BYTES), new FrontmatterParser());

    @TempDir
    Path work;

    @Test
    void readsOnlyTheSelectedEntryAndPreservesBody() throws IOException {
        final var body = "\r\n# Instructions\r\n\r\nDo the work.\r\n";
        final var jar = jar(Map.of(
                SELECTED,
                ("\ufeff---\r\nname: \"selected\"\r\ndescription: 'It is precise: pick me'\r\n"
                                + "other: ignored\r\n---\r\n" + body)
                        .getBytes(UTF_8),
                "other/SKILL.md",
                "Not selected".getBytes(UTF_8),
                "skills/selected/references/guide.md",
                "Guide \u00e9\n".getBytes(UTF_8),
                "references/guide.md",
                "Wrong guide".getBytes(UTF_8)));
        assertEquals(new ParsedSkill("selected", "It is precise: pick me", body), archive.read(jar, SELECTED));
        assertEquals("Guide \u00e9\n", archive.resource(jar, SELECTED, "references/guide.md"));
        assertThrows(NoSuchFileException.class, () -> archive.read(jar, "skills/Selected/SKILL.md"));
        assertThrows(NoSuchFileException.class, () -> archive.read(jar, "SKILL.md"));
        assertThrows(NoSuchFileException.class, () -> archive.resource(jar, SELECTED, "guide.md"));
        assertThrows(NoSuchFileException.class, () -> archive.resource(jar, "other/SKILL.md", "references/guide.md"));
    }

    @Test
    void missingSkillDoesNotGiveAccessToResources() throws IOException {
        final var jar = jar(Map.of("skills/selected/resource.txt", "Not accessible".getBytes(UTF_8)));
        assertThrows(NoSuchFileException.class, () -> archive.resource(jar, SELECTED, "resource.txt"));
    }

    @Test
    void readsAnExplicitSkillFileAndResourcesRelativeToIt() throws IOException {
        final var jar = jar(Map.of(
                "custom/instructions.md", "Custom instructions".getBytes(UTF_8),
                "custom/SKILL.md", "Not selected".getBytes(UTF_8),
                "custom/guide.txt", "Guide".getBytes(UTF_8),
                "root-instructions", "Root instructions".getBytes(UTF_8)));
        assertEquals("custom/instructions.md", SkillJar.validateEntry("custom/instructions.md"));
        assertEquals(
                "Custom instructions",
                archive.read(jar, "custom/instructions.md").body());
        assertEquals("Guide", archive.resource(jar, "custom/instructions.md", "guide.txt"));
        assertEquals("Root instructions", archive.read(jar, "root-instructions").body());
        assertThrows(NoSuchFileException.class, () -> archive.read(jar, "custom/Instructions.md"));
    }

    @Test
    void rejectsAbsoluteAndAmbiguousPathsAndDirectoryEntries() throws IOException {
        final var jar = jar(Map.of(SELECTED, "Body".getBytes(UTF_8), "skills/selected/dir/", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> SkillJar.validateEntry(null));
        for (final var path : List.of(
                "../secret", "/secret", "C:/secret", "./secret", "a//b", "a\\b", "a/../b", "a/", "a/ /b", "a\nb", "")) {
            assertThrows(IllegalArgumentException.class, () -> SkillJar.validateEntry(path), path);
            assertThrows(IllegalArgumentException.class, () -> archive.resource(jar, SELECTED, path), path);
            assertThrows(IllegalArgumentException.class, () -> archive.read(jar, path), path);
        }
        assertThrows(NoSuchFileException.class, () -> archive.read(jar, "skills/selected/dir"));
        assertThrows(NoSuchFileException.class, () -> archive.resource(jar, SELECTED, "dir"));
    }

    @Test
    void boundsCompressedEntriesAndRejectsInvalidUtf8() throws IOException {
        final var jar = jar(Map.of(
                SELECTED,
                "Body".getBytes(UTF_8),
                "oversized/SKILL.md",
                new byte[1024 * 1024 + 1],
                "skills/selected/full.txt",
                "x".repeat(1024 * 1024).getBytes(UTF_8),
                "skills/selected/large.txt",
                new byte[1024 * 1024 + 1],
                "skills/selected/invalid.txt",
                new byte[] {(byte) 0xc3, 0x28}));
        assertTrue(assertThrows(IOException.class, () -> archive.read(jar, "oversized/SKILL.md"))
                .getMessage()
                .contains("exceeds"));
        assertEquals(1024 * 1024, archive.resource(jar, SELECTED, "full.txt").length());
        assertTrue(assertThrows(IOException.class, () -> archive.resource(jar, SELECTED, "large.txt"))
                .getMessage()
                .contains("exceeds"));
        assertTrue(assertThrows(IOException.class, () -> archive.resource(jar, SELECTED, "invalid.txt"))
                .getMessage()
                .contains("UTF-8"));
    }

    @Test
    void appliesConfiguredLimitToBothKindsOfEntry() throws IOException {
        final var jar =
                jar(Map.of(SELECTED, "12345".getBytes(UTF_8), "skills/selected/guide.md", "12345".getBytes(UTF_8)));
        final var exact = new SkillJar(new SkillsJarConfiguration(5), new FrontmatterParser());
        final var smaller = new SkillJar(new SkillsJarConfiguration(4), new FrontmatterParser());
        assertEquals("12345", exact.read(jar, SELECTED).body());
        assertEquals("12345", exact.resource(jar, SELECTED, "guide.md"));
        assertThrows(IOException.class, () -> smaller.read(jar, SELECTED));
        assertThrows(IOException.class, () -> smaller.resource(jar, SELECTED, "guide.md"));
    }

    @Test
    void usesTheSameParserAsFilesystemSkills() throws IOException {
        final var body = "# Heading\n\nThe first instruction.\n";
        final var jar = jar(Map.of(SELECTED, body.getBytes(UTF_8), "SKILL.md", "---\nname: broken".getBytes(UTF_8)));
        assertEquals(new ParsedSkill("selected", "The first instruction.", body), archive.read(jar, SELECTED));
        assertEquals("---\nname: broken", archive.read(jar, "SKILL.md").body());
    }

    private Path jar(final Map<String, byte[]> entries) throws IOException {
        final var file = work.resolve("skills.jar");
        try (final var out = new JarOutputStream(Files.newOutputStream(file))) {
            for (final var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return file;
    }
}
