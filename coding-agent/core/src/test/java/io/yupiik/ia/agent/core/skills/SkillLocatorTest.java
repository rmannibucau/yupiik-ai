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
package io.yupiik.ia.agent.core.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.skills.SkillLocator.SkillDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillLocatorTest {
    private static final SkillLocator LOCATOR =
            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser())));

    @Test
    void parsesBomCrLfAndQuotedFrontmatterWithoutReformattingTheBody() {
        final var body = "\r\n# Heading\r\nInstructions.\r\n";
        assertEquals(
                new FrontmatterParser.ParsedSkill("declared", "Description: quoted", body),
                new FrontmatterParser()
                        .parse(
                                "\uFEFF---\r\nname: 'declared'\r\ndescription: \"Description: quoted\"\r\n---\r\n"
                                        + body,
                                "fallback"));
    }

    @Test
    void fallsBackToTheDirectoryNameAndFirstMeaningfulLine() {
        final var body = "\n# Heading\n  First instruction.  \nAnother instruction.";
        final var expected = new FrontmatterParser.ParsedSkill("fallback", "First instruction.", body);
        assertEquals(expected, new FrontmatterParser().parse(body, "fallback"));
        assertEquals(expected, new FrontmatterParser().parse("---\nname: ''\ndescription: \n---\n" + body, "fallback"));

        final var unclosed = "---\nname: ignored\n";
        assertEquals(
                new FrontmatterParser.ParsedSkill("fallback", "---", unclosed),
                new FrontmatterParser().parse(unclosed, "fallback"));
    }

    @Test
    void escapesCatalogMarkupWithoutChangingDescriptorValues() {
        final var skill = new SkillLocator.SkillDescriptor("a<&>", "x &amp; </description></available_skills>");
        assertEquals("""
                <available_skills>
                <skill><name>a&lt;&amp;&gt;</name><description>x &amp;amp; &lt;/description&gt;&lt;/available_skills&gt;</description></skill>
                </available_skills>""", LOCATOR.renderCatalog(List.of(skill)));
    }

    @Nested
    @FusionSupport(modules = IsolatesNamesFilesDescriptorsAndCatalogsAcrossRoots.Module.class)
    class IsolatesNamesFilesDescriptorsAndCatalogsAcrossRoots {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of(
                        "yca.workingDir",
                        temp.resolve("first").toString(),
                        "yca.home",
                        temp.resolve("home").toString(),
                        "yca.storageHome",
                        temp.resolve("storage").toString()));
            }
        }

        @Test
        void mergesCatalogContributionsBeforeDefaultLoaders(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var scope = "session";
            final var contributed = new SkillDescriptor("shared", "Listener metadata");
            final var other = new SkillDescriptor("contributed", "Additional metadata");
            final var locator = new SkillLocator(
                    List.of(loader(Map.of("shared", "Default metadata", "local", "Local metadata"))), emitter(event -> {
                        if (event instanceof SkillCatalogEvent catalog) {
                            assertSame(scope, catalog.sessionId());
                            assertEquals(temp, catalog.workdir());
                            catalog.contribute(contributed);
                            catalog.contribute(List.of(other, new SkillDescriptor("shared", "Duplicate metadata")));
                        }
                    }));
            assertEquals(
                    List.of(contributed, other, new SkillDescriptor("local", "Local metadata")),
                    locator.catalog(configuration, temp, scope));
        }

        @Test
        void acceptsAuthoritativeResponsesIncludingAnAbsentResource(
                @Fusion final CodingAgentConfiguration configuration) throws IOException {
            final var scope = "session";
            final var locator = new SkillLocator(
                    List.of(loader(Map.of("shared", "fallback body"), Map.of("shared", "fallback resource"))),
                    emitter(event -> {
                        switch (event) {
                            case SkillCatalogEvent catalog -> catalog.respond(List.of());
                            case SkillLoadEvent load -> {
                                assertSame(scope, load.sessionId());
                                assertEquals(temp, load.workdir());
                                assertEquals("shared", load.name());
                                if (load.resource() == null) {
                                    load.respond("listener body");
                                } else {
                                    assertEquals("companion.md", load.resource());
                                    load.respond(null);
                                }
                            }
                            default -> throw new AssertionError(event);
                        }
                    }));
            assertEquals(List.of(), locator.catalog(configuration, temp, scope));
            assertEquals("listener body", locator.skill(configuration, "shared", temp, scope));
            assertNull(locator.skillResource(configuration, "shared", "companion.md", temp, scope));
        }

        @Test
        void vetoPreventsLoaderAndFilesystemRecovery(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var scope = "session";
            final var root = temp.resolve("veto-project");
            final var file = skill(root.resolve(".yca/skills"), "blocked", "Filesystem metadata");
            final var defaults = List.of(
                    new DefaultSkillLoader(new FrontmatterParser()),
                    loader(Map.of("with-resource", "Extension body"), Map.of("with-resource", "Extension resource")));
            final var noop = new SkillLocator(defaults, emitter(event -> {}));
            final var locator = new SkillLocator(defaults, emitter(event -> {
                switch (event) {
                    case SkillCatalogEvent catalog -> {
                        catalog.contribute(new SkillDescriptor("contributed", "Listener metadata"));
                        catalog.veto();
                    }
                    case SkillLoadEvent load -> {
                        load.veto();
                        load.respond("Listener content");
                    }
                    default -> throw new AssertionError(event);
                }
            }));
            assertEquals(
                    List.of(new SkillDescriptor("blocked", "Filesystem metadata")),
                    noop.filesystemSkills(configuration, root, scope));
            assertEquals(Files.readString(file), noop.skill(configuration, "blocked", root, scope));
            assertEquals(
                    "Extension resource",
                    noop.skillResource(configuration, "with-resource", "companion.md", root, scope));
            assertEquals(List.of(), locator.catalog(configuration, root, scope));
            assertEquals(List.of(), locator.filesystemSkills(configuration, root, scope));
            assertEquals(List.of(), locator.skillDirectories(configuration, root, scope));
            assertNull(locator.find(configuration, "blocked", root, scope));
            assertNull(locator.skill(configuration, "blocked", root, scope));
            assertNull(locator.skillResource(configuration, "with-resource", "companion.md", root, scope));
        }

        @Test
        void combinesLoadersInOrder(final @Fusion CodingAgentConfiguration configuration) throws IOException {
            final var root = temp.resolve("loader-project");
            final var locator = new SkillLocator(List.of(
                    loader(Map.of("duplicate", "first")), loader(Map.of("duplicate", "second", "extra", "other"))));
            final var selection = "session";
            final var expected = List.of("duplicate", "extra");
            final var catalog = locator.catalog(configuration, root, selection);
            assertEquals(
                    expected,
                    catalog.stream().map(SkillLocator.SkillDescriptor::name).toList());
            assertEquals(new SkillLocator.SkillDescriptor("duplicate", "first"), catalog.getFirst());
            assertEquals(catalog, locator.availableSkills(configuration, root));
            assertEquals(catalog, locator.availableSkills(configuration, root, selection));
            assertEquals(expected, locator.skillNames(configuration, root));
            assertEquals(expected, locator.skillNames(configuration, root, selection));
            assertEquals(locator.renderCatalog(catalog), locator.availableSkillsCatalog(configuration, root));
            assertEquals("first", locator.skill(configuration, "duplicate", root, selection));
            assertEquals("other", locator.skill(configuration, "extra", root, selection));
        }

        @Test
        void doesNotReadCatalogsToLoadABody(@Fusion final CodingAgentConfiguration configuration) throws IOException {
            final var loader = new SkillLoader() {
                @Override
                public List<SkillLocator.SkillDescriptor> catalog(
                        final CodingAgentConfiguration config, final Path workdir) {
                    throw new AssertionError("Body lookup must not enumerate the catalog");
                }

                @Override
                public String load(
                        final CodingAgentConfiguration config,
                        final Path workdir,
                        final String name,
                        final String resource)
                        throws IOException {
                    if ("unavailable".equals(name)) {
                        throw new IOException("Unavailable body");
                    }
                    return null;
                }
            };
            final var present = loader(Map.of("present", "body", "unavailable", "shadow"));
            final var locator = new SkillLocator(List.of(loader, present));
            final var selection = "session";
            assertEquals("body", locator.skill(configuration, "present", temp, selection));
            assertNull(locator.skill(configuration, "missing", temp, selection));
            assertThrows(IOException.class, () -> locator.skill(configuration, "unavailable", temp, selection));
        }

        @Test
        void resourcesUseTheFirstOwnerEvenWhenUnavailable(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var root = temp.resolve("resource-project");
            final var file = skill(root.resolve(".yca/skills"), "shared", "Filesystem metadata");
            final var local = new DefaultSkillLoader(new FrontmatterParser());
            final var first = loader(Map.of("shared", "first body"), Map.of());
            final var second = loader(
                    Map.of("shared", "second body", "unique", "another body"),
                    Map.of("shared", "shadow resource", "unique", "unique resource"));
            final var selection = "session";
            final var locator = new SkillLocator(List.of(first, second));
            assertEquals("first body", locator.skill(configuration, "shared", root, selection));
            assertNull(locator.skillResource(configuration, "shared", "companion.md", root, selection));
            assertEquals(
                    "unique resource", locator.skillResource(configuration, "unique", "companion.md", root, selection));

            final var filesystemFirst = new SkillLocator(List.of(local, second));
            assertEquals(file, filesystemFirst.find(configuration, "shared", root));
            assertNull(filesystemFirst.skillResource(configuration, "shared", "companion.md", root, selection));

            final var extensionFirst = new SkillLocator(List.of(second, local));
            assertNull(extensionFirst.find(configuration, "shared", root));
            assertEquals(
                    "shadow resource",
                    extensionFirst.skillResource(configuration, "shared", "companion.md", root, selection));
        }

        @Test
        void isolatesNamesFilesDescriptorsAndCatalogsAcrossRoots(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var first = temp.resolve("first");
            final var second = temp.resolve("second");
            final var firstShared = skill(first.resolve(".opencode/skills"), "shared", "First description");
            final var secondShared = skill(second.resolve(".opencode/skills"), "shared", "Second description");
            skill(first.resolve(".yca/skills"), "only-first", "First only");
            skill(second.resolve(".claude/skills"), "only-second", "Second only");
            for (final var root : List.of(first, second, first)) {
                final var isFirst = root.equals(first);
                assertEquals(isFirst ? firstShared : secondShared, LOCATOR.find(configuration, "shared", root));
                assertNull(LOCATOR.find(configuration, isFirst ? "only-second" : "only-first", root));
                final var names = LOCATOR.skillNames(configuration, root);
                assertTrue(names.containsAll(List.of("shared", isFirst ? "only-first" : "only-second")));
                assertFalse(names.contains(isFirst ? "only-second" : "only-first"));
                final var descriptors = LOCATOR.availableSkills(configuration, root);
                assertTrue(descriptors.contains(new SkillLocator.SkillDescriptor(
                        "shared", isFirst ? "First description" : "Second description")));
                final var catalog = LOCATOR.availableSkillsCatalog(configuration, root);
                assertTrue(catalog.contains(isFirst ? "First description" : "Second description"));
                assertFalse(catalog.contains(isFirst ? "Second description" : "First description"));
                assertFalse(catalog.contains("private body"));
            }
        }
    }

    @Nested
    @FusionSupport(modules = RequiresExplicitRootAndRetainsGlobalSkillDirectories.Module.class)
    class RequiresExplicitRootAndRetainsGlobalSkillDirectories {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of(
                        "yca.workingDir",
                        temp.resolve("project").toString(),
                        "yca.home",
                        temp.resolve("home").toString(),
                        "yca.storageHome",
                        temp.resolve("storage").toString()));
            }
        }

        @Test
        void requiresExplicitRootAndRetainsGlobalSkillDirectories(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var root = temp.resolve("project");
            final var local = skill(root.resolve(".yca/skills"), "local", "Local description");
            final var globalDirs = List.of(
                    temp.resolve("storage/skills"),
                    temp.resolve("home/.agents/skills"),
                    temp.resolve("home/.config/opencode/skills"),
                    temp.resolve("home/.claude/skills"));
            for (var i = 0; i < globalDirs.size(); i++) {
                final var name = "global-" + i;
                final var file = skill(globalDirs.get(i), name, "Global description " + i);
                assertEquals(file, LOCATOR.find(configuration, name, configuration.resolveWorkingDir()));
                assertEquals(file, LOCATOR.find(configuration, name, temp.resolve("other")));
            }
            assertEquals(local, LOCATOR.find(configuration, "local", configuration.resolveWorkingDir()));
            assertThrows(NullPointerException.class, () -> LOCATOR.find(configuration, "local", null));
            assertThrows(NullPointerException.class, () -> LOCATOR.skillDirectories(configuration, null));
            assertThrows(NullPointerException.class, () -> LOCATOR.availableSkillsCatalog(configuration, null));
            assertThrows(
                    IllegalArgumentException.class, () -> LOCATOR.skillDirectories(configuration, Path.of("relative")));
            assertThrows(
                    IllegalArgumentException.class, () -> LOCATOR.find(configuration, "local", Path.of("relative")));
            final var directories = LOCATOR.skillDirectories(configuration, temp.resolve("other"));
            assertEquals(
                    globalDirs,
                    directories.stream().filter(globalDirs::contains).toList());
        }
    }

    @Nested
    @FusionSupport(modules = PreservesAncestorFirstAndDirectoryAndGlobalPrecedence.Module.class)
    class PreservesAncestorFirstAndDirectoryAndGlobalPrecedence {
        @TempDir
        static Path temp;

        public static class Module extends ConfigurationTestModule {
            public Module() {
                super(Map.of(
                        "yca.workingDir",
                        temp.resolve("unrelated").toString(),
                        "yca.home",
                        temp.resolve("home").toString(),
                        "yca.storageHome",
                        temp.resolve("storage").toString()));
            }
        }

        @Test
        void preservesAncestorFirstAndDirectoryAndGlobalPrecedence(@Fusion final CodingAgentConfiguration configuration)
                throws IOException {
            final var ancestor = temp.resolve("ancestor");
            final var nested = ancestor.resolve("nested");
            skill(ancestor.resolve(".opencode/skills"), "duplicate", "Ancestor opencode");
            skill(ancestor.resolve(".claude/skills"), "duplicate", "Ancestor claude");
            final var winner = skill(nested.resolve(".yca/skills"), "duplicate", "Nested YCA");
            skill(nested.resolve(".agents/skills"), "agents", "Project Agents");
            skill(temp.resolve("home/.agents/skills"), "agents", "User Agents");
            skill(ancestor.resolve(".opencode/skills"), "agents", "Compatibility");
            skill(nested.resolve(".opencode/skills"), "duplicate", "Nested opencode");
            skill(temp.resolve("storage/skills"), "duplicate", "Global duplicate");
            assertEquals(winner, LOCATOR.find(configuration, "duplicate", nested));
            assertEquals(
                    List.of(
                            new SkillLocator.SkillDescriptor("duplicate", "Nested YCA"),
                            new SkillLocator.SkillDescriptor("agents", "Project Agents")),
                    LOCATOR.availableSkills(configuration, nested));
            final var actual = LOCATOR.skillDirectories(configuration, nested.resolve("../nested"));
            assertEquals(
                    List.of(
                            ancestor.resolve(".yca/skills"),
                            nested.resolve(".yca/skills"),
                            temp.resolve("storage/skills"),
                            ancestor.resolve(".agents/skills"),
                            nested.resolve(".agents/skills"),
                            temp.resolve("home/.agents/skills"),
                            ancestor.resolve(".opencode/skills"),
                            ancestor.resolve(".claude/skills")),
                    actual.stream()
                            .filter(path -> path.startsWith(ancestor)
                                            && !path.startsWith(nested.resolve(".opencode"))
                                            && !path.startsWith(nested.resolve(".claude"))
                                    || path.equals(temp.resolve("storage/skills"))
                                    || path.equals(temp.resolve("home/.agents/skills")))
                            .toList());
        }
    }

    private static EventSender emitter(final Consumer<Object> listener) {
        return new EventSender(new Emitter() {
            @Override
            public <T> void emit(final T event) {
                listener.accept(event);
            }
        });
    }

    private static SkillLoader loader(final Map<String, String> skills) {
        return loader(skills, Map.of());
    }

    private static SkillLoader loader(final Map<String, String> skills, final Map<String, String> resources) {
        return new SkillLoader() {
            @Override
            public List<SkillLocator.SkillDescriptor> catalog(
                    final CodingAgentConfiguration configuration, final Path projectDir) {
                return skills.entrySet().stream()
                        .map(entry -> new SkillLocator.SkillDescriptor(entry.getKey(), entry.getValue()))
                        .toList();
            }

            @Override
            public String load(
                    final CodingAgentConfiguration configuration,
                    final Path projectDir,
                    final String name,
                    final String resource) {
                return (resource == null ? skills : resources).get(name);
            }
        };
    }

    private static Path skill(final Path directory, final String name, final String description) throws IOException {
        final var file = directory.resolve(name).resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "---\nname: " + name + "\ndescription: " + description + "\n---\nprivate body");
        return file;
    }
}
