/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.BestieContentSecrets;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.maven.MavenResolver;
import io.yupiik.ia.agent.skillsjar.SkillJar;
import io.yupiik.ia.agent.skillsjar.SkillsJarConfiguration;
import java.time.Clock;
import java.util.Map;

/** Single journal-backed knowledge authority, shared by foreground, workers and bounded learning. */
@DefaultScoped
public class BestieKnowledgeProducer {
    @Bean
    @ApplicationScoped
    public BestieRememberAuthority rememberAuthority(
            final BestieConfigurationService configuration,
            final CodingAgentConfiguration runtime,
            final JsonMapper mapper,
            final BestieContentSecrets secrets) {
        return new BestieRememberAuthority(configuration, runtime, mapper, secrets);
    }

    @Bean
    @ApplicationScoped
    public KnowledgeRecords records(final BestieJournal journal, final JsonMapper mapper) {
        return new KnowledgeRecords(journal, mapper);
    }

    @Bean
    @ApplicationScoped
    public BestieKnowledgeService knowledge(final KnowledgeRecords records) {
        return new BestieKnowledgeService(records);
    }

    @Bean
    @ApplicationScoped
    public LearningSources sources(final KnowledgeRecords records, final JsonMapper mapper) {
        return new LearningSources(records, mapper);
    }

    @Bean
    @ApplicationScoped
    public BestieOwnedSessionPurge ownedSessionPurge(
            final KnowledgeRecords records, final ServiceAdmissionGate gate, final FileSessionStore store) {
        return BestieOwnedSessionPurge.forFileStore(records, gate, store);
    }

    @Bean
    @ApplicationScoped
    public BestieKnowledgeManagementService fileKnowledgeManagement(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final ReportService reports,
            final BestieOwnedSessionPurge transcripts) {
        return new BestieKnowledgeManagementService(records, knowledge, sources, reports::recover, transcripts);
    }

    /** Explicit unsupported-backend composition retains the fail-closed participant. */
    public BestieKnowledgeManagementService knowledgeManagement(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final ReportService reports,
            final ServiceAdmissionGate gate) {
        return new BestieKnowledgeManagementService(
                records, knowledge, sources, reports::recover, new BestieOwnedSessionPurge(records, gate));
    }

    @Bean
    @ApplicationScoped
    public BestieKnowledgeAdapter adapter(
            final CodingAgentConfiguration runtime,
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final BestieConfigurationService configuration,
            final MavenResolver resolver,
            final SkillJar archive,
            final SkillsJarConfiguration skillsJars) {
        return new BestieKnowledgeAdapter(
                runtime,
                knowledge,
                records,
                clock,
                () -> {
                    final var learning = configuration.resolve().settings().learning();
                    if (learning == null
                            || !Boolean.TRUE.equals(learning.enabled())
                            || learning.publication() == null) {
                        return BestieKnowledgeService.Mode.OFF;
                    }
                    return switch (learning.publication()) {
                        case off -> BestieKnowledgeService.Mode.OFF;
                        case review -> BestieKnowledgeService.Mode.REVIEW;
                        case automatic -> BestieKnowledgeService.Mode.AUTOMATIC;
                    };
                },
                () -> {
                    final var settings = configuration.resolve().settings().knowledge();
                    return settings == null || !skillsJars.enabled() ? Map.of() : settings.skillJars();
                },
                resolver,
                archive);
    }
}
