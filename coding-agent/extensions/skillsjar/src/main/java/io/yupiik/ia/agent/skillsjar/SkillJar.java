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

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads explicitly named entries without mounting or extracting a SkillsJar. */
@DefaultScoped
public class SkillJar {
    private final int maxEntryBytes;
    private final FrontmatterParser parser;

    public SkillJar(final SkillsJarConfiguration configuration, final FrontmatterParser parser) {
        this.maxEntryBytes = configuration.maxEntryBytes();
        this.parser = parser;
    }

    /** Reads one exact, case-sensitive skill entry. */
    public FrontmatterParser.ParsedSkill read(final Path jar, final String entry) throws IOException {
        final var skill = validateEntry(entry);
        try (final var zip = new ZipFile(jar.toFile())) {
            final var slash = skill.lastIndexOf('/');
            final var dot = skill.lastIndexOf('.');
            final var name = slash < 0
                    ? (dot > 0 ? skill.substring(0, dot) : skill)
                    : skill.substring(skill.lastIndexOf('/', slash - 1) + 1, slash);
            return parser.parse(readText(zip, exactEntry(zip, skill), maxEntryBytes), name);
        }
    }

    /** Reads a UTF-8 resource relative to the selected skill entry's directory. */
    public String resource(final Path jar, final String entry, final String resource) throws IOException {
        final var skill = validateEntry(entry);
        final var sibling = skill.substring(0, skill.lastIndexOf('/') + 1) + validateEntry(resource);
        try (final var zip = new ZipFile(jar.toFile())) {
            exactEntry(zip, skill);
            return readText(zip, exactEntry(zip, sibling), maxEntryBytes);
        }
    }

    /** Returns the unchanged relative JAR entry path, or throws {@link IllegalArgumentException} if invalid. */
    public static String validateEntry(final String path) {
        if (path == null
                || path.contains("\\")
                || path.contains(":")
                || path.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a relative JAR entry path");
        }
        for (final var segment : path.split("/", -1)) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Expected a relative JAR entry path without empty or dot segments");
            }
        }
        return path;
    }

    private static ZipEntry exactEntry(final ZipFile zip, final String name) throws IOException {
        final var entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory() || !name.equals(entry.getName())) {
            throw new NoSuchFileException(zip.getName() + "!/" + name);
        }
        return entry;
    }

    private static String readText(final ZipFile zip, final ZipEntry entry, final int limit) throws IOException {
        if (entry.getSize() > limit) {
            throw tooLarge(entry, limit);
        }
        try (final var stream = zip.getInputStream(entry)) {
            final var bytes = stream.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw tooLarge(entry, limit);
            }
            return UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (final CharacterCodingException invalidText) {
            throw new IOException("JAR entry is not valid UTF-8: " + entry.getName(), invalidText);
        }
    }

    private static IOException tooLarge(final ZipEntry entry, final int limit) {
        return new IOException("JAR entry exceeds " + limit + " bytes: " + entry.getName());
    }
}
