/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.framework.build.api.scanning.Bean;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.ConfigurationCatalog;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.git.BestieGitPolicy;
import io.yupiik.ia.agent.bestie.git.BestieGitPublicationLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPublisher;
import io.yupiik.ia.agent.bestie.git.BestieGitService;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSchedule;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ReportPrivacyService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerCredentials;
import io.yupiik.ia.agent.bestie.secrets.BestieVaultConfiguration;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.service.BestieForegroundSessionRetention;
import io.yupiik.ia.agent.bestie.service.BestieIdleObservation;
import io.yupiik.ia.agent.bestie.service.BestieRoutineMaintenance;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.BestieRunRetention;
import io.yupiik.ia.agent.bestie.service.BestieTaskSessionRetention;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.gitproxy.GitOutboundPack;
import io.yupiik.ia.agent.gitproxy.GitPackNativeIndex;
import io.yupiik.ia.agent.gitproxy.Gits;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;

/** Lazy composition only. Inspection never starts the control socket, scheduler or a worker. */
@DefaultScoped
public class BestieControllerProducer {
    private static final String MAX_WORKERS = "yca.bestie.controller.maxWorkers";

    /** Forward only the vault policy and trusted credential-file locator, never its contents or ambient environment. */
    public static List<String> workerCommand(final BestieProductProfile profile, final Configuration configuration) {
        final var command = new ArrayList<>(workerCommand(profile));
        configuration.get(BestieVaultConfiguration.ITERATIONS_PROPERTY).ifPresent(value -> {
            final var iterations = BestieVaultConfiguration.validateIterations(Integer.parseInt(value));
            command.add(1, "-D" + BestieVaultConfiguration.ITERATIONS_PROPERTY + "=" + iterations);
        });
        configuration.get("yca.bestie.vault.credentialFile").ifPresent(value -> {
            final var path = Path.of(value);
            if (!path.isAbsolute()
                    || !path.equals(path.normalize())
                    || value.codePoints().anyMatch(Character::isISOControl)) {
                throw new SecurityException("Invalid vault credential locator");
            }
            command.add(1, "-Dyca.bestie.vault.credentialFile=" + path);
        });
        return List.copyOf(command);
    }

    /** Same executable/classpath and trusted locations; no ambient JVM arguments or environment are forwarded. */
    public static List<String> workerCommand(final BestieProductProfile profile) {
        final var imageCode = System.getProperty("org.graalvm.nativeimage.imagecode");
        if (imageCode != null) {
            if (!"runtime".equals(imageCode)) {
                throw new IllegalStateException(
                        "unsupported-capability: native worker launch requires runtime evidence");
            }
            final var executable = NativeWorkerLauncherResolver.resolve(
                    ProcessHandle.current().info().command(), Path.of("/proc/self/exe"));
            return List.of(
                    executable.toString(),
                    "-Djdk.httpclient.disableRetryConnect=true",
                    "-Djdk.httpclient.enableAllMethodRetry=false",
                    "-Duser.home=" + System.getProperty("user.home"),
                    "-Dyca.storageHome=" + profile.baseHome(),
                    "-Dyca.configuration.json=" + profile.baseConfiguration(),
                    "-Dyca.bestie.home=" + profile.home(),
                    "bestie",
                    "worker",
                    "--interactive",
                    "false");
        }
        final var javaHome = System.getProperty("java.home");
        final var classpath = System.getProperty("java.class.path");
        if (javaHome == null || javaHome.isBlank() || classpath == null || classpath.isBlank()) {
            throw new IllegalStateException(
                    "unsupported-capability: JVM worker execution requires a qualified JVM and artifact"
                            + " classpath; native inspection does not authorize a host execution fallback");
        }
        return List.of(
                Path.of(javaHome)
                        .toAbsolutePath()
                        .normalize()
                        .resolve("bin/java")
                        .toString(),
                "-XX:ActiveProcessorCount=8",
                "-Djava.util.concurrent.ForkJoinPool.common.parallelism=16",
                "-Djdk.httpclient.disableRetryConnect=true",
                "-Djdk.httpclient.enableAllMethodRetry=false",
                "-Duser.home=" + System.getProperty("user.home"),
                "-Dyca.storageHome=" + profile.baseHome(),
                "-Dyca.configuration.json=" + profile.baseConfiguration(),
                "-Dyca.bestie.home=" + profile.home(),
                "-cp",
                classpath,
                "io.yupiik.fusion.framework.api.main.CliLauncher",
                "bestie",
                "worker",
                "--interactive",
                "false");
    }

    @Bean
    @ApplicationScoped
    public BestieGitPolicy gitPolicy(
            final BestieConfigurationService configuration, final BestieVaultService vault, final JsonMapper mapper) {
        return new BestieGitPolicy(configuration::resolve, vault::vault, mapper);
    }

    @Bean
    @ApplicationScoped
    public BestieGitService gitService(
            final BestieProductProfile profile,
            final BestieGitPolicy policy,
            final SecretRegistry secrets,
            final Clock clock,
            final KnowledgeRecords records,
            final ServiceAdmissionGate gate,
            final BestieJournal journal,
            final JsonMapper mapper) {
        final var ledger = new BestieGitPublicationLedger(journal, mapper, clock);
        return new BestieGitService(profile.home(), policy, secrets, clock, null, records, gate, ledger, () -> {
            try {
                final var git = Gits.resolve(System.getenv("PATH"));
                final var bwrap = Path.of("/usr/bin/bwrap");
                final var prlimit = Path.of("/usr/bin/prlimit");
                return new BestieGitPublisher(
                        ledger,
                        () -> journal.snapshot().revision(),
                        profile.home().resolve("git-publication"),
                        new GitPackNativeIndex(git, bwrap, prlimit),
                        new GitOutboundPack(git, bwrap, prlimit),
                        SSLContext.getDefault());
            } catch (final NoSuchAlgorithmException failure) {
                throw new IllegalStateException("Git publication TLS unavailable", failure);
            }
        });
    }

    @Bean
    @ApplicationScoped
    @Destroy(order = 1) // Close the tools' HTTPS transport after the coordinator stops.
    public BestieCustomTools customTools(
            final BestieConfigurationService configuration,
            final CodingAgentConfiguration runtime,
            final CustomToolCatalog catalog,
            final SecretRegistry secrets,
            final JsonMapper mapper,
            final BestieWorkerCredentials credentials,
            final BestieScratch scratch) {
        for (final var tool : runtime.tools().custom()) {
            tool.environment().set().values().forEach(secrets::registerMandatoryValues);
            for (final var name : tool.environment().inherit()) {
                final var value = System.getenv(name);
                if (value != null) {
                    secrets.registerMandatoryValues(value);
                }
            }
        }
        final var https = configuration.resolve().settings().execution().https();
        return new BestieCustomTools(
                configuration::resolve,
                runtime,
                catalog,
                mapper,
                new PersistentContentSecrets(secrets)::redact,
                credentials,
                scratch,
                https);
    }

    @Bean
    @ApplicationScoped
    public BestieCoordinator coordinator(
            final BestieJournal journal,
            final JsonMapper mapper,
            final Clock clock,
            final ConfigurationCatalog catalog,
            final AdmissionAuthority authority,
            final WorkerLauncher workers,
            final SecretRegistry secrets,
            final BestieCoordinator.ReportFactory reports,
            final BestieGitService git,
            final BestieCustomTools customTools,
            final Configuration configuration,
            final EventSender emitter) {
        final int maxWorkers;
        try {
            maxWorkers = configuration.get(MAX_WORKERS).map(Integer::parseInt).orElse(1);
        } catch (final NumberFormatException invalid) {
            throw new IllegalArgumentException(MAX_WORKERS + " must be an integer from 1 to 128");
        }
        if (maxWorkers < 1 || maxWorkers > 128) {
            throw new IllegalArgumentException(MAX_WORKERS + " must be an integer from 1 to 128");
        }
        return new BestieCoordinator(
                journal,
                mapper,
                clock,
                catalog,
                authority,
                workers,
                new ResultSanitizer(new PersistentContentSecrets(secrets)),
                maxWorkers,
                1000,
                reports,
                git,
                customTools,
                emitter);
    }

    @Bean
    @ApplicationScoped
    public BestieRunRetention runRetention(final BestieJournal journal, final JsonMapper mapper, final Clock clock) {
        return new BestieRunRetention(journal, mapper, clock, 1000);
    }

    @Bean
    @ApplicationScoped
    public BestieTaskSessionRetention taskSessionRetention(
            final BestieJournal journal,
            final KnowledgeRecords records,
            final LearningSources sources,
            final FileSessionStore store,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock,
            final BestieRunRetention runs) {
        return new BestieTaskSessionRetention(records, sources, store, gate, mapper, clock, () -> {
            final var holds = runs.currentHolds();
            final var loaded = new CoordinatorRecords(journal, mapper).read();
            KnowledgeRecords.require(holds.revision() == loaded.revision(), "Session retention holds changed");
            return new BestieTaskSessionRetention.Holds(
                    holds.revision(),
                    loaded.state().runs().values().stream()
                            .filter(run -> !holds.runs().contains(run.id()))
                            .filter(run -> loaded.state().runs().values().stream()
                                    .noneMatch(other -> holds.runs().contains(other.id())
                                            && records.specFingerprint(other.spec())
                                                    .equals(records.specFingerprint(run.spec()))))
                            .map(run -> records.specFingerprint(run.spec()))
                            .collect(toSet()));
        });
    }

    @Bean
    @ApplicationScoped
    public BestieForegroundSessionRetention foregroundSessionRetention(
            final KnowledgeRecords records,
            final LearningSources sources,
            final FileSessionStore store,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock) {
        return new BestieForegroundSessionRetention(records, sources, store, gate, mapper, clock);
    }

    @Bean
    @ApplicationScoped
    public BestieController.MaintenanceFactory routineMaintenance(
            final BestieJournal primary,
            final ReportService reporting,
            final FileSessionStore store,
            final Clock clock,
            final JsonMapper mapper,
            final BestieCoordinator coordinator,
            final InboxService inbox,
            final BestieConfigurationService configuration) {
        return pending -> {
            final var journal = primary.forMaintenance(pending);
            final var gate = new ServiceAdmissionGate(coordinator.serviceGate().home(), journal, mapper);
            final var records = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(records, mapper);
            final var runs = runRetention(journal, mapper, clock);
            final var sessions = taskSessionRetention(journal, records, sources, store, gate, mapper, clock, runs);
            final var foreground = foregroundSessionRetention(records, sources, store, gate, mapper, clock);
            final var transcripts = BestieOwnedSessionPurge.forFileStore(records, gate, store);
            final var reports = reporting.forMaintenance(journal);
            final var maintenance = new BestieRoutineMaintenance(
                    journal,
                    reports,
                    runs,
                    sessions,
                    foreground,
                    clock,
                    () -> {
                        final var retention = configuration.resolve().settings().retention();
                        return retention == null
                                ? RetentionRules.defaults()
                                : new RetentionRules(
                                        Duration.parse(retention.maxAge()),
                                        retention.maxSnapshotsInspectedPerRunPerCycle());
                    },
                    new TaskRunCleanup(
                            journal,
                            mapper,
                            runs,
                            coordinator,
                            reports,
                            inbox.forMaintenance(journal),
                            transcripts,
                            pending));
            return new BestieController.MaintenanceActions(
                    maintenance, maintenance::nextDeadline, maintenance::compactOnStartup);
        };
    }

    @Bean
    @ApplicationScoped
    public ServiceControlServer serviceControlServer(final BestieCoordinator coordinator) {
        return new ServiceControlServer(
                coordinator.serviceGate(),
                coordinator::drainService,
                coordinator::prepareServiceStop,
                coordinator::verifyServiceOwnership);
    }

    @Bean
    @ApplicationScoped
    public BestieController controller(
            final BestieCoordinator coordinator,
            final BestieRunDelivery delivery,
            final BestieLearningLifecycle learning,
            final BestieLearningSchedule learningSchedule,
            final BestieJournal journal,
            final JsonMapper mapper,
            final BestieController.MaintenanceFactory maintenance,
            final ReportPrivacyService reportPrivacy,
            final ServiceControlServer lifecycle) {
        final var observation = new BestieIdleObservation(journal, mapper, coordinator::snapshot);
        return new BestieController(
                coordinator,
                delivery,
                128,
                wakeAt -> {
                    try {
                        final var definition = learningSchedule.current();
                        if (!coordinator.admitLearningOpportunity(definition, observation, wakeAt)) {
                            final var cleanup = learning.cleanupStaging();
                            if (wakeAt != null && !cleanup.reasons().isEmpty()) {
                                wakeAt.accept(Instant.MIN);
                            }
                            return new BestieController.LearningObservation(
                                    cleanup.reasons().isEmpty()
                                            ? definition == null ? "schedule-disabled" : "not-due"
                                            : String.join(",", cleanup.reasons()),
                                    cleanup.calls(),
                                    cleanup.reused());
                        }
                        final var result = learning.idleTick(observation);
                        return new BestieController.LearningObservation(
                                result.reasons().isEmpty() ? "assessed" : String.join(",", result.reasons()),
                                result.calls(),
                                result.reused());
                    } catch (final IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                },
                lifecycle,
                current -> learning.tick(
                        () -> current.getAsBoolean() ? observation.get() : BestieLearningLifecycle.Idle.UNKNOWN),
                () -> {
                    final var recovered = reportPrivacy.recover(16);
                    return recovered.size() == 16
                            || recovered.stream().anyMatch(progress -> !"complete".equals(progress.status()));
                },
                maintenance);
    }
}
