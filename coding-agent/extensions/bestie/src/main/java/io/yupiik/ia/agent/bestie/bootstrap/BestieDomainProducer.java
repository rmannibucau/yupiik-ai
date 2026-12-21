/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieResourceRetentionConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.location.ViewerLocationAuthority;
import io.yupiik.ia.agent.bestie.management.BestieRuns;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.service.BestieContentSecrets;
import io.yupiik.ia.agent.bestie.service.BestieOwnerStorageAccounting;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.DiagnosticService;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.ui.BestieActivityBudgetSummary;
import io.yupiik.ia.agent.bestie.ui.BestieActivityObservations;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.bestie.ui.BestieCoordinatorPages;
import io.yupiik.ia.agent.bestie.ui.BestieCustomToolChoices;
import io.yupiik.ia.agent.bestie.ui.BestieKnowledgePage;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieReportPage;
import io.yupiik.ia.agent.bestie.ui.BestieReportUsersPage;
import io.yupiik.ia.agent.bestie.ui.BestieSecretsPage;
import io.yupiik.ia.agent.bestie.ui.BestieTaskChoices;
import io.yupiik.ia.agent.bestie.ui.BestieTaskModelPreview;
import io.yupiik.ia.agent.bestie.ui.BestieUiComposition;
import io.yupiik.ia.agent.bestie.ui.BestieUiResources;
import io.yupiik.ia.agent.bestie.web.BestieAccessCapabilities;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Clock;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** One home-scoped commit authority and immutable per-process management boundaries. No startup side effects. */
@DefaultScoped
public class BestieDomainProducer {
    @Bean
    @ApplicationScoped
    public ViewerLocationAuthority viewerLocations(final BestieProductProfile profile) {
        return new ViewerLocationAuthority(profile.home());
    }

    @Bean
    @ApplicationScoped
    public BestieJournal journal(final BestieProductProfile profile) {
        return new BestieJournal(profile.home().resolve("state/journal"));
    }

    @Bean
    @ApplicationScoped
    public BestieContentSecrets contentSecrets(
            final SecretRegistry secrets, final BestieConfigurationService configuration) {
        return new BestieContentSecrets(secrets, () -> configuration.resolve().effective());
    }

    @Bean
    @ApplicationScoped
    public StaticReportSanitizer contentSanitizer(final BestieContentSecrets secrets) {
        return new StaticReportSanitizer(secrets);
    }

    @Bean
    @ApplicationScoped
    public InboxService inbox(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final BestieConfigurationService configuration) {
        return InboxService.withRetentionCeiling(journal, mapper, clock, sanitizer, () -> {
            final var retention = configuration.resolve().settings().retention();
            final var maximum = retention == null ? RetentionRules.DEFAULT_MAX_AGE : Duration.parse(retention.maxAge());
            final var inbox = retention == null ? null : retention.inbox();
            final var age = inbox == null || inbox.maxAge() == null ? null : Duration.parse(inbox.maxAge());
            return new RetentionRules(maximum).effectiveAge(age);
        });
    }

    @Bean
    @ApplicationScoped
    public ReportPrivacyService reportPrivacy(
            final BestieJournal journal,
            final JsonMapper mapper,
            final ReportService reports,
            final InboxService inbox,
            final BestieOwnedSessionPurge ownedSessionPurge,
            final RuntimeContainer container) {
        return new ReportPrivacyService(journal, mapper, reports, inbox, ownedSessionPurge, request -> {
            // Borrow the existing owner only for an explicit purge/recovery, never for construction or reads.
            try (final var coordinator = container.lookup(BestieCoordinator.class)) {
                return coordinator.instance().reportPrivacyCancellation(request);
            }
        });
    }

    @Bean
    @ApplicationScoped
    public BestieForegroundOwnership foregroundOwnership(
            final BestieProductProfile profile, final BestieJournal journal, final JsonMapper mapper) {
        return new BestieForegroundOwnership(profile.home(), journal, mapper);
    }

    @Bean
    @ApplicationScoped
    public DiagnosticService diagnostics(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final StaticReportSanitizer sanitizer,
            final BestieConfigurationService configuration) {
        return DiagnosticService.withRetentionCeiling(
                journal,
                mapper,
                clock,
                sanitizer,
                () -> {
                    final var retention = configuration.resolve().settings().retention();
                    final var maximum =
                            retention == null ? RetentionRules.DEFAULT_MAX_AGE : Duration.parse(retention.maxAge());
                    final var configured = retention == null ? null : retention.diagnostics();
                    final var age = configured == null || configured.maxAge() == null
                            ? null
                            : Duration.parse(configured.maxAge());
                    return new RetentionRules(maximum).effectiveAge(age);
                },
                1024L * 1024,
                64L * 1024 * 1024);
    }

    @Bean
    @ApplicationScoped
    public BestieAccessCapabilities webCapabilities(final Clock clock, final BestieConfigurationService configuration) {
        return new BestieAccessCapabilities(
                clock,
                Set.of("rpc", "stream", "manage", "configure"),
                configuration.resolve().jwt());
    }

    /** OS-private local home establishes the one local owner; HTTP still requires pairing.
     * The marker is not a password and is never accepted as an HTTP authorization credential.
     */
    @Bean
    @ApplicationScoped
    public BestieManagement.Owner managementOwner(final BestieProductProfile profile) {
        final var home = profile.home();
        try {
            if (!Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)
                    || !home.equals(home.toRealPath())
                    || Files.getPosixFilePermissions(home, LinkOption.NOFOLLOW_LINKS).stream()
                            .anyMatch(permission -> permission.name().startsWith("GROUP_")
                                    || permission.name().startsWith("OTHERS_"))
                    || !Files.getOwner(home, LinkOption.NOFOLLOW_LINKS)
                            .equals(home.getFileSystem()
                                    .getUserPrincipalLookupService()
                                    .lookupPrincipalByName(System.getProperty("user.name")))) {
                throw new IllegalStateException("Bestie Owner requires an initialized private home owned by this user");
            }
            return new BestieManagement.Owner("local-owner");
        } catch (final IOException | UnsupportedOperationException failure) {
            throw new IllegalStateException("Bestie Owner private-home authentication is unavailable", failure);
        }
    }

    @Bean
    @ApplicationScoped
    public BestieUiResources uiResources() {
        return new BestieUiResources(BestieDomainProducer.class.getClassLoader());
    }

    @Bean
    @ApplicationScoped
    public BestieOwnerStorageAccounting storageAccounting(
            final BestieProductProfile profile,
            final Clock clock,
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieRunRetention runs,
            final ReportService reports,
            final FileSessionStore store,
            final InboxService inbox,
            final BestieConfigurationService configuration) {
        return new BestieOwnerStorageAccounting(
                profile.home(), clock, journal, mapper, runs, reports, store, inbox, () -> {
                    final var resolved = configuration.resolve();
                    final var retention = resolved.settings().retention();
                    final var maximum =
                            retention == null ? RetentionRules.DEFAULT_MAX_AGE : Duration.parse(retention.maxAge());
                    final var rules = new RetentionRules(maximum);
                    final var ceilings = new LinkedHashMap<String, String>();
                    ceilings.put("runs", ceiling(rules, retention == null ? null : retention.runs()));
                    ceilings.put("inbox", ceiling(rules, retention == null ? null : retention.inbox()));
                    ceilings.put("sessions", ceiling(rules, retention == null ? null : retention.sessions()));
                    ceilings.put("diagnostics", ceiling(rules, retention == null ? null : retention.diagnostics()));
                    ceilings.put("proposals", ceiling(rules, retention == null ? null : retention.proposals()));
                    ceilings.put("backups", ceiling(rules, retention == null ? null : retention.backups()));
                    final var reportsConfiguration = resolved.settings().reports();
                    ceilings.put(
                            "reports",
                            rules.effectiveAge(
                                            reportsConfiguration == null || reportsConfiguration.retention() == null
                                                    ? null
                                                    : Duration.parse(reportsConfiguration.retention()))
                                    .toString());
                    return new BestieOwnerStorageAccounting.Policy(
                            resolved.snapshot().revision(), maximum, ceilings);
                });
    }

    private String ceiling(final RetentionRules rules, final BestieResourceRetentionConfiguration category) {
        return rules.effectiveAge(
                        category == null || category.maxAge() == null ? null : Duration.parse(category.maxAge()))
                .toString();
    }

    /** Wrap the shared authorities; never create a second controller, report store or admission service. */
    @Bean
    @ApplicationScoped
    public BestieManagement management(
            final JsonMapper mapper,
            final BestieJournal journal,
            final BestieConfigurationService configuration,
            final BestieRuns runs,
            final InboxService inbox,
            final DiagnosticService diagnostics,
            final BestieCoordinator coordinator,
            final ReportService reports,
            final ReportPrivacyService reportPrivacy,
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords knowledgeRecords,
            final BestieKnowledgeManagementService knowledgeManagement,
            final BestieProductProfile profile,
            final Clock clock,
            final BestieOwnerStorageAccounting accounting,
            final BestieRememberAuthority rememberAuthority,
            final ViewerLocationAuthority viewerLocations,
            final BestieActivityOwners owners,
            final BestieManagement.Owner owner,
            final BestieSecretsPage secrets,
            final BestieReportUsersPage reportUsers,
            final CustomToolCatalog customTools,
            final BestieTaskModelPreview modelPreview) {
        final var knowledgePage =
                new BestieKnowledgePage(knowledge, knowledgeRecords, clock, rememberAuthority, knowledgeManagement);
        return BestieUiComposition.managed(
                        mapper,
                        journal,
                        configuration,
                        inbox,
                        diagnostics,
                        new BestieActivityObservations(
                                        profile.home(),
                                        () -> journal.inspect(BestieJournal.Inspection::snapshot),
                                        inbox,
                                        clock,
                                        runs::inspectActivity,
                                        accounting,
                                        () -> {
                                            final var resolved = configuration.resolve();
                                            final var retention =
                                                    resolved.settings().retention();
                                            return new BestieActivityObservations.Retention(
                                                    resolved.snapshot().revision(),
                                                    retention == null
                                                            ? RetentionRules.DEFAULT_MAX_AGE.toString()
                                                            : retention.maxAge(),
                                                    resolved.settings().monitoring() == null
                                                                    || resolved.settings()
                                                                                    .monitoring()
                                                                                    .refreshInterval()
                                                                            == null
                                                            ? "PT2S"
                                                            : resolved.settings()
                                                                    .monitoring()
                                                                    .refreshInterval());
                                        })
                                .observeJournalStorage(journal::storageUsage)
                                .observeBudgets(new BestieActivityBudgetSummary(
                                        journal,
                                        mapper,
                                        clock,
                                        configuration::resolve,
                                        new ConfigurationCatalog(configuration, mapper),
                                        1))
                                .observeOwners(() -> {
                                    final var observed = new LinkedHashMap<>(owners.snapshot());
                                    observed.put("storageRetention", accounting.metadata());
                                    return Collections.unmodifiableMap(observed);
                                }),
                        new BestieCoordinatorPages(coordinator, mapper),
                        new BestieReportPage(owner, journal, reports, reportPrivacy, viewerLocations::location),
                        knowledgePage)
                .withPort("secrets", secrets)
                .withPort("report-users", reportUsers)
                .withPort(
                        BestieTaskChoices.PAGE,
                        new BestieTaskChoices(owner, configuration::resolve, knowledgePage, modelPreview))
                .withPort(
                        BestieCustomToolChoices.PAGE,
                        new BestieCustomToolChoices(
                                customTools,
                                () -> {
                                    final var settings =
                                            configuration.resolve().settings().customTools();
                                    return settings != null && settings.enabled();
                                },
                                (requestOwner, policy) -> owner.equals(requestOwner)
                                        ? customToolNames(configuration, mapper, policy)
                                        : Set.of()));
    }

    private Set<String> customToolNames(
            final BestieConfigurationService configuration, final JsonMapper mapper, final String policy) {
        // Only the live trusted owner document supplies authority, never a draft or the catalog itself.
        try {
            final var bestie = configuration.resolve().effective().get("bestie");
            if (!(bestie instanceof Map<?, ?> settings)
                    || !(settings.get("executionPolicies") instanceof Map<?, ?> policies)
                    || !(policies.get(policy) instanceof Map<?, ?> definition)) {
                return Set.of();
            }
            final var decoded = mapper.fromString(BestieWorkerProducer.Policy.class, mapper.toString(definition));
            return decoded.tools() == null ? Set.of() : Set.copyOf(decoded.tools());
        } catch (final RuntimeException invalidPolicy) {
            // A malformed/removed policy must not turn discovery into an unrestricted catalog listing.
            return Set.of();
        }
    }
}
