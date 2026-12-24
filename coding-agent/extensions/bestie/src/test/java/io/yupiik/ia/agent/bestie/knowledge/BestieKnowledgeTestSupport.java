/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.ia.agent.bestie.configuration.BestieKnowledgeConfiguration.SkillJarRegistration;
import io.yupiik.ia.agent.maven.MavenResolver;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import java.time.Clock;
import java.util.Map;
import java.util.function.Supplier;

/** Creates knowledge adapters for fixtures without application discovery. */
public final class BestieKnowledgeTestSupport {
    private BestieKnowledgeTestSupport() {}

    public static BestieKnowledgeAdapter testAdapter(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final Supplier<BestieKnowledgeService.Mode> publicationMode) {
        return testAdapter(knowledge, records, clock, publicationMode, Map::of, null, null);
    }

    public static BestieKnowledgeAdapter testAdapter(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final Supplier<BestieKnowledgeService.Mode> publicationMode,
            final Supplier<Map<String, SkillJarRegistration>> skillJars,
            final MavenResolver mavenResolver,
            final SkillJar archive) {
        return new BestieKnowledgeAdapter(
                knowledge, records, clock, publicationMode, skillJars, mavenResolver, archive);
    }
}
