/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.ia.agent.bestie.configuration.BestieKnowledgeConfiguration.SkillJarRegistration;
import io.yupiik.ia.agent.maven.MavenResolver;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A session's authorized coordinates, not a copy or digest of its archive contents. */
final class BestieSkillJars {
    private final Map<String, SkillJarRegistration> registrations = new TreeMap<>();
    private final MavenResolver resolver;
    private final SkillJar archive;

    BestieSkillJars(
            final Map<String, SkillJarRegistration> catalog,
            final String task,
            final MavenResolver resolver,
            final SkillJar archive) {
        this.resolver = resolver;
        this.archive = archive;
        catalog.forEach((id, registration) -> {
            if (registration.enabledFor(task)) {
                registrations.put("jar:" + id, registration);
            }
        });
    }

    boolean enabled() {
        return !registrations.isEmpty();
    }

    List<BestieKnowledgeAdapter.Skill> skills() {
        final var skills = new ArrayList<BestieKnowledgeAdapter.Skill>();
        registrations.forEach((id, registration) -> {
            final var skill = read(registration, archive::read);
            if (skill != null) {
                skills.add(new BestieKnowledgeAdapter.Skill(id, skill.description()));
            }
        });
        return skills;
    }

    String skill(final String id) {
        final var skill = id == null ? null : read(registrations.get(id), archive::read);
        return skill == null ? null : skill.body();
    }

    String resource(final String id, final String resource) {
        return id == null || resource == null || resource.isBlank()
                ? null
                : read(registrations.get(id), (jar, entry) -> archive.resource(jar, entry, resource));
    }

    private <T> T read(final SkillJarRegistration registration, final ArchiveRead<T> read) {
        if (registration == null) {
            return null;
        }
        try {
            final var jar = resolver.local(registration.gav());
            return jar == null ? null : read.read(jar, registration.entry());
        } catch (final IOException | IllegalArgumentException unavailable) {
            // No download, filesystem fallback, or disclosure of cache paths on a miss.
            return null;
        }
    }

    @FunctionalInterface
    private interface ArchiveRead<T> {
        T read(Path jar, String entry) throws IOException;
    }
}
