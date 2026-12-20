/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.connection;

import static io.yupiik.ia.agent.bestie.connection.ManagedHttpsInvocation.CONTRACT;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.ia.agent.bestie.configuration.BestieHttpsConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Objects;
import java.util.stream.Collectors;

/** Controller-only configuration. Read under the home gate; owner updates must take that same gate. */
public final class ManagedHttpsPolicy {
    public static final String TOOL = "managed_https_status";
    public static final String INTEGRATION = "managed-https:status-v1";
    public static final String PIN = CONTRACT;
    public static final String FILE = "managed-https-status-v1";
    private static final int MAX_BYTES = 80 * 1024;

    private final Path home;
    private final RestrictedHttps transport;
    private final BestieHttpsConfiguration limits;
    private final Runnable validateConfiguration;

    public ManagedHttpsPolicy(final Path home) {
        this(home, null, null, () -> {});
    }

    public ManagedHttpsPolicy(
            final Path home,
            final RestrictedHttps transport,
            final BestieHttpsConfiguration limits,
            final Runnable validateConfiguration) {
        this.home = home;
        this.transport = transport;
        this.limits = limits == null ? BestieHttpsConfiguration.DEFAULT : limits;
        this.validateConfiguration = Objects.requireNonNull(validateConfiguration);
    }

    public static boolean selected(final TaskDefinition task) {
        return task != null
                && task.restrictions() != null
                && task.restrictions().tools() != null
                && task.restrictions().tools().contains(TOOL);
    }

    public String pin(final String task, final String taskRevision) {
        return load(task, taskRevision).pin();
    }

    public Authorized requireCurrent(final RunSpec spec) {
        if (!selected(spec.task())) {
            if (spec.pins().containsKey(PIN)) {
                throw denied();
            }
            return null;
        }
        final var current = load(spec.taskId(), spec.taskRevision());
        if (!current.pin().equals(spec.pins().get(PIN))) {
            throw denied();
        }
        return current;
    }

    private Authorized load(final String task, final String taskRevision) {
        try {
            validateConfiguration.run();
            ServiceAdmissionGate.privatePath(home, true);
            final var path = home.resolve(FILE);
            final var before = ServiceAdmissionGate.privatePath(path, false);
            if (!before.isRegularFile() || before.size() > MAX_BYTES) {
                throw denied();
            }
            final byte[] bytes;
            try (final var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            final var after = ServiceAdmissionGate.privatePath(path, false);
            if (bytes.length > MAX_BYTES
                    || bytes.length != before.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || before.fileKey() == null
                    || !before.fileKey().equals(after.fileKey())) {
                throw denied();
            }
            final var lines = new String(bytes, US_ASCII).lines().toList();
            // Header explicitly asserts deployment qualification, independently of task and worker data.
            if (lines.size() < 5
                    || lines.size() > 36
                    || !CONTRACT.equals(lines.getFirst())
                    || !task.equals(lines.get(2))
                    || !taskRevision.equals(lines.get(3))) {
                throw denied();
            }
            final var operations = new HashMap<ManagedHttpsInvocation.Name, NamedHttpsReads.Operation>();
            for (final var line : lines.subList(4, lines.size())) {
                final var fields = line.split(" ", -1);
                if (fields.length != 5
                        || operations.putIfAbsent(
                                        new ManagedHttpsInvocation.Name(fields[0], fields[1]), readOperation(fields))
                                != null) {
                    throw denied();
                }
            }
            final var owner = new ManagedHttpsInvocation.OwnerPolicy(lines.get(1), operations, transport);
            final var selection = new ManagedHttpsInvocation.Selection(CONTRACT, operations.keySet());
            final var pins = ManagedHttpsInvocation.admit("policy", selection, owner, route())
                    .grants()
                    .values();
            final var pin = owner.revision() + "\n"
                    + pins.stream()
                            .sorted(Comparator.comparing((ManagedHttpsInvocation.Grant g) ->
                                            g.name().connection())
                                    .thenComparing(g -> g.name().operation()))
                            .map(g -> g.name().connection() + " " + g.name().operation() + " " + g.fingerprint())
                            .collect(Collectors.joining("\n"));
            return new Authorized(owner, selection, pin);
        } catch (final IOException | RuntimeException invalid) {
            throw denied(); // Never propagate parser diagnostics (which can include endpoint values).
        }
    }

    private NamedHttpsReads.Operation readOperation(final String[] fields) {
        final var timeout = Duration.ofMillis(Long.parseLong(fields[3]));
        final var maxBodyBytes = Integer.parseInt(fields[4]);
        if (timeout.compareTo(Duration.ofSeconds(limits.maxTimeoutSeconds())) > 0
                || maxBodyBytes > limits.maxResponseBytes()) {
            throw denied();
        }
        return new NamedHttpsReads.Operation(URI.create(fields[2]), timeout, maxBodyBytes);
    }

    public void checkConfiguration() {
        validateConfiguration.run();
    }

    public static ManagedHttpsInvocation.Route route() {
        return ManagedHttpsInvocation.Route.QUALIFIED_STATUS_V1;
    }

    private static BestieJournal.JournalException denied() {
        return new BestieJournal.JournalException(
                "unsupported-capability", "Managed HTTPS policy unavailable or changed");
    }

    public record Authorized(
            ManagedHttpsInvocation.OwnerPolicy owner, ManagedHttpsInvocation.Selection selection, String pin) {
        public ManagedHttpsInvocation.Scope scope(final String run) {
            return ManagedHttpsInvocation.admit(run, selection, owner, route());
        }
    }
}
