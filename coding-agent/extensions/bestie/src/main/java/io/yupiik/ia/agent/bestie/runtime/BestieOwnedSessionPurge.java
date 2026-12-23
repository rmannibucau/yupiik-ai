/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionStorageLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Model-free, fail-closed transcript purge participant. Imported sources are read-only.
 *
 * Non-content locators precede journal exclusions. Only newly proven owned, positively closed
 * foreground generations, their closed one-shot child histories and creation-proven closed tasks in the configured FileSessionStore
 * can be rewritten. The service gate
 * excludes admission/resume/foreground append while FileSessionStore excludes local file writers.
 * Legacy/import-aliased/unknown representations remain pending, not falsely complete.
 * Neither exclusion nor refusal proves cancellation, termination or erasure of model memory.
 */
public final class BestieOwnedSessionPurge {
    private static final String MANIFEST = "owned-session-purge-manifest";
    private static final String EVENTS = "owned-session-purge-events";
    private static final int MAX_LOCATORS = 1024;
    private static final int MAX_RECORDS = 4096;
    private final KnowledgeRecords records;
    private final ServiceAdmissionGate gate;
    private FileSessionStore store;
    private BestieTaskTranscriptPurge tasks;

    /** Explicit supported backend composition; the ordinary two-argument participant stays fail-closed. */
    public static BestieOwnedSessionPurge forFileStore(
            final KnowledgeRecords records, final ServiceAdmissionGate gate, final FileSessionStore store) {
        final var participant = new BestieOwnedSessionPurge(records, gate);
        participant.store = Objects.requireNonNull(store);
        participant.tasks = new BestieTaskTranscriptPurge(records, store, gate);
        return participant;
    }

    public BestieOwnedSessionPurge(final KnowledgeRecords records, final ServiceAdmissionGate gate) {
        this.records = Objects.requireNonNull(records);
        this.gate = Objects.requireNonNull(gate);
    }

    /** Serializes management validation, locator publication and exclusions with foreground append. */
    public <T> T exclusive(final Supplier<T> action) {
        try (final var _ = gate.exclusive()) {
            return action.get();
        }
    }

    /** A run can settle before any task session was created. Never infer absence from an incomplete selection. */
    public void cleanupTask(final String id, final String specification) {
        exclusive(() -> {
            if (records
                    .readEntries("task-transcript-owner", BestieTaskTranscriptPurge.Ownership.class)
                    .values()
                    .stream()
                    .anyMatch(owner -> specification.equals(owner.invocation()))) {
                requireTaskComplete(KnowledgeCatalog.claimDigest("task-cleanup:" + id), selectTask(specification));
            }
            return null;
        });
    }

    /** Freeze owner identities, not an early digest boundary of a still-live writer. No mutation. */
    public TaskSelection selectTask(final String specification) {
        final var owners = records.readEntries("task-transcript-owner", BestieTaskTranscriptPurge.Ownership.class);
        final var sessions = new HashSet<String>();
        owners.forEach((session, owner) -> {
            if (specification.equals(owner.invocation())) {
                sessions.add(session.entityId());
            }
        });
        final var children = records.readEntries("child-transcript-owner", ChildOwnership.class);
        boolean changed;
        do {
            changed = false;
            for (final var child : children.entrySet()) {
                if (sessions.contains(child.getValue().foreground())
                        && sessions.add(child.getKey().entityId())) {
                    changed = true;
                }
            }
        } while (changed && sessions.size() <= MAX_LOCATORS);
        final var locators = availableLocators().stream()
                .filter(l -> sessions.contains(l.session()))
                .toList();
        final var unresolved = sessions.isEmpty()
                || sessions.size() > MAX_LOCATORS
                || locators.size() > MAX_LOCATORS
                || !locators.stream().map(Locator::session).collect(toSet()).containsAll(sessions)
                || locators.stream().mapToLong(l -> l.recordDigests().size()).sum() > MAX_RECORDS;
        return new TaskSelection(specification, unresolved ? List.of() : locators, unresolved);
    }

    private List<Locator> availableLocators() {
        final var result = new ArrayList<Locator>();
        for (final var entry : records.entries("learning-source")) {
            if (records.available(entry)) {
                final var source = records.read(entry, LearningSources.Registration.class);
                result.add(new Locator(
                        source.id(),
                        KnowledgeCatalog.claimDigest(source.root()),
                        source.session(),
                        entry.digests().getFirst(),
                        source.boundaries().keySet().stream().sorted().toList(),
                        source.historical(),
                        source.purpose()));
            }
        }
        return result;
    }

    /** Selected task/child cleanup never excludes a whole learning source or claims whole-home proof. */
    public void requireTaskComplete(final String request, final TaskSelection selection) {
        exclusive(() -> {
            if (selection.unresolved() || store == null) {
                throw new Pending(
                        store == null
                                ? "Owned task purge pending: unsupported session backend"
                                : "Owned task purge pending: missing or over-capacity task ownership");
            }
            final var current = selectTask(selection.specification());
            final var frozen =
                    selection.locators().stream().map(this::locatorIdentity).collect(toSet());
            if (current.unresolved()
                    || !frozen.equals(current.locators().stream()
                            .map(this::locatorIdentity)
                            .collect(toSet()))) {
                throw new Pending("Owned task purge pending: selected task ownership changed");
            }
            final var kind = "report-task-purge-final";
            final var complete = records.latest(kind, request, TaskFinal.class).orElse(null);
            final var selected = complete == null ? current.locators() : complete.locators();
            final var sessions = selected.stream().map(Locator::session).collect(toSet());
            final var events = new LinkedHashMap<String, LearningSources.InvocationLocator>();
            final var capturedEvents = complete == null
                    ? records
                            .readEntries("invocation-cleanup", LearningSources.InvocationLocator.class)
                            .values()
                            .stream()
                            .filter(e -> sessions.contains(e.session()))
                            .toList()
                    : complete.events();
            if (capturedEvents.size() > MAX_RECORDS) {
                throw new Pending("Owned task purge pending: invocation capacity exceeded");
            }
            for (final var event : capturedEvents) {
                final var previous = events.putIfAbsent(event.eventDigest(), event);
                if (event.version() != 2
                        || !KnowledgeCatalog.claimDigest(store.dir().toString()).equals(event.rootDigest())
                        || previous != null && !previous.equals(event)) {
                    throw new Pending("Owned task purge pending: unsupported invocation lineage");
                }
            }
            rewrite(availableLocators(), selected, events, sessions, ignored -> true, () -> {
                if (complete == null) {
                    records.commit(
                            KnowledgeCatalog.claimDigest("report-task-final:" + request),
                            records.revision(),
                            kind,
                            request,
                            new TaskFinal(selected, capturedEvents));
                }
            });
            return null;
        });
    }

    private String locatorIdentity(final Locator locator) {
        return locator.sourceId() + "\n" + locator.session() + "\n" + locator.rootDigest() + "\n" + locator.purpose()
                + "\n" + locator.imported();
    }

    /**
     * Trusted producer join, BEFORE the first runtime is returned. Generation one is only admitted
     * by openNew; resume requires a previous binding and therefore advances the owner generation.
     * Existing/legacy bindings never acquire new creation proof on resume.
     */
    public void createdForeground(final String session, final long generation) {
        if (store == null || generation != 1) {
            return;
        }
        exclusive(() -> {
            if (!SessionStorageLayout.isGeneratedSessionId(session)) {
                throw new IllegalStateException("Foreground creation lacks generated identity");
            }
            final var binding =
                    records.latest("foreground-runtime", session, Map.class).orElseThrow();
            try {
                final var folder = store.sessionDir(session).toAbsolutePath().normalize();
                if (!folder.toRealPath().equals(folder)) {
                    throw new IOException("Aliased foreground creation path");
                }
                final var attributes =
                        Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isDirectory() || attributes.fileKey() == null || Files.size(store.path(session)) != 0) {
                    throw new IOException("Foreground creation is not a fresh directory");
                }
                records.commit(
                        KnowledgeRecords.transaction(),
                        records.revision(),
                        "foreground-transcript-owner",
                        session,
                        new Ownership(
                                KnowledgeCatalog.claimDigest(store.dir().toString()),
                                (String) binding.get("source"),
                                attributes.fileKey().toString()));
            } catch (final IOException failure) {
                throw new IllegalStateException("Cannot prove foreground transcript creation", failure);
            }
            return null;
        });
    }

    /** Independent journal publication: cleanup locators must survive removal of source blobs. */
    public long prepare(final String request, final boolean missingPriorLocators, final long expectedRevision) {
        if (records.latest(MANIFEST, request, Manifest.class).isPresent()) {
            return expectedRevision;
        }
        final var locators = new ArrayList<Locator>();
        var count = 0;
        var overflow = missingPriorLocators;
        for (final var entry : records.entries("learning-source")) {
            if (!records.available(entry)) {
                continue;
            }
            final var source = records.read(entry, LearningSources.Registration.class);
            final var imported = source.historical() || source.purpose() == LearningSources.Purpose.HISTORICAL;
            if (locators.size() >= MAX_LOCATORS || count + source.boundaries().size() > MAX_RECORDS) {
                overflow = true;
                break;
            }
            count += source.boundaries().size();
            locators.add(new Locator(
                    source.id(),
                    KnowledgeCatalog.claimDigest(source.root()),
                    source.session(),
                    entry.digests().getFirst(),
                    source.boundaries().keySet().stream().sorted().toList(),
                    imported,
                    source.purpose()));
        }
        final var events =
                records.readEntries("invocation-cleanup", LearningSources.InvocationLocator.class).values().stream()
                        .toList();
        final var eventRevision = records.commit(
                        KnowledgeRecords.transaction(), expectedRevision, EVENTS, request, new EventManifest(events))
                .sequence();
        return records.commit(
                        KnowledgeCatalog.claimDigest("owned-session-purge:" + request),
                        eventRevision,
                        MANIFEST,
                        request,
                        new Manifest(locators, overflow))
                .sequence();
    }

    /** Retries/restarts consult durable locators, never the now-purgeable source registry. */
    public void requireComplete(final String request) {
        exclusive(() -> {
            requireCompleteExclusive(request);
            return null;
        });
    }

    private void requireCompleteExclusive(final String request) {
        if (records.latest(MANIFEST, request, Manifest.class).isEmpty()) {
            throw new Pending("Owned transcript purge pending: missing cleanup locators");
        }
        final var exclusions = records.exclusions();
        final var captured = new HashSet<String>();
        final var locators = new ArrayList<Locator>();
        for (final var manifest : records.readEntries(MANIFEST, Manifest.class).values()) {
            if (manifest.overflow()) {
                throw new Pending("Owned transcript purge pending: incomplete or over-capacity locators");
            }
            manifest.locators().forEach(locator -> captured.add(locator.registrationDigest()));
            locators.addAll(manifest.locators());
        }
        if (records.entries("learning-source").stream()
                .anyMatch(entry -> exclusions.contains(entry.digests().getFirst())
                        && !captured.contains(entry.digests().getFirst()))) {
            throw new Pending("Owned transcript purge pending: uncaptured source ownership");
        }
        // Qualify ALL selected locators before any physical mutation, including import aliases.
        final var selected = locators.stream()
                .filter(locator -> exclusions.contains(locator.registrationDigest()))
                .toList();
        final var events = new LinkedHashMap<String, LearningSources.InvocationLocator>();
        for (final var manifest :
                records.readEntries(EVENTS, EventManifest.class).values()) {
            for (final var event : manifest.events()) {
                if (event.version() != 2
                        || event.sources().isEmpty()
                        || store == null
                        || !KnowledgeCatalog.claimDigest(store.dir().toString()).equals(event.rootDigest())) {
                    throw new Pending("Owned transcript purge pending: invalid invocation lineage");
                }
                final var previous = events.putIfAbsent(event.eventDigest(), event);
                if (previous != null && !previous.equals(event)) {
                    throw new Pending("Owned transcript purge pending: ambiguous invocation lineage");
                }
            }
        }
        final var eventTargets = events.values().stream()
                .filter(event -> event.sources().stream().anyMatch(exclusions::contains))
                .map(LearningSources.InvocationLocator::session)
                .collect(toSet());
        rewrite(
                locators,
                selected,
                events,
                eventTargets,
                event -> event.sources().stream().anyMatch(exclusions::contains),
                () -> {});
    }

    private void rewrite(
            final List<Locator> locators,
            final List<Locator> selected,
            final Map<String, LearningSources.InvocationLocator> events,
            final Set<String> eventTargets,
            final Predicate<LearningSources.InvocationLocator> removeEvent,
            final Runnable qualifiedAction) {
        final var qualified = new ArrayList<>(selected);
        for (final var target : eventTargets) {
            if (qualified.stream().noneMatch(locator -> locator.session().equals(target))) {
                qualified.add(locators.stream()
                        .filter(locator -> locator.session().equals(target))
                        .findFirst()
                        .orElseThrow(() -> new Pending("Owned transcript purge pending: missing invocation target")));
            }
        }
        final var liveSources = records.readEntries("learning-source", LearningSources.Registration.class)
                .values();
        final var owners = new HashMap<String, Ownership>();
        for (final var locator : qualified) {
            if (store == null
                    || locator.imported()
                    || (locator.purpose() != LearningSources.Purpose.FOREGROUND
                            && locator.purpose() != LearningSources.Purpose.SUBAGENT
                            && locator.purpose() != LearningSources.Purpose.TASK)
                    || !SessionStorageLayout.isGeneratedSessionId(locator.session())
                    || !KnowledgeCatalog.claimDigest(store.dir().toString()).equals(locator.rootDigest())
                    || locators.stream()
                            .anyMatch(other -> other.session().equals(locator.session())
                                    && (other.imported() || !other.sourceId().equals(locator.sourceId())))
                    || liveSources.stream()
                            .anyMatch(other -> other.session().equals(locator.session())
                                    && (other.historical()
                                            || other.purpose() != locator.purpose()
                                            || !other.id().equals(locator.sourceId())))) {
                throw new Pending("Owned transcript purge pending: unknown, imported or unsupported ownership");
            }
            final Ownership owner;
            if (locator.purpose() == LearningSources.Purpose.TASK) {
                try {
                    // The outer service exclusion stays held through every physical rewrite below.
                    owner = tasks.requireClosed(locator, locators);
                } catch (final IllegalStateException unresolved) {
                    throw new Pending("Owned transcript purge pending: task creation or closure is unresolved");
                }
            } else if (locator.purpose() == LearningSources.Purpose.SUBAGENT) {
                final var child = records.latest("child-transcript-owner", locator.session(), ChildOwnership.class)
                        .orElseThrow(() -> new Pending("Owned transcript purge pending: missing child creation proof"));
                final var closed = records.latest("child-transcript-closed", locator.session(), ChildOwnership.class)
                        .orElse(null);
                final var origin = records.latest("child-session-origin", child.origin(), Map.class)
                        .orElse(Map.of());
                if (!child.equals(closed)
                        || !Objects.equals(origin.get("session"), locator.session())
                        || !Objects.equals(origin.get("source"), locator.sourceId())) {
                    throw new Pending("Owned transcript purge pending: child writer is unresolved");
                }
                if (child.generation() == 0) {
                    try {
                        tasks.requireChildRootClosed(child, locators);
                    } catch (final IllegalStateException unresolved) {
                        throw new Pending("Owned transcript purge pending: task child root closure is unresolved");
                    }
                } else {
                    final var foreground = records.latest("foreground", child.foreground(), Map.class)
                            .orElse(Map.of());
                    final var rootOwner = records.latest(
                                    "foreground-transcript-owner", child.foreground(), Ownership.class)
                            .orElseThrow(
                                    () -> new Pending("Owned transcript purge pending: missing root creation proof"));
                    if (!child.equals(closed)
                            || !Objects.equals(origin.get("session"), locator.session())
                            || !Objects.equals(origin.get("source"), locator.sourceId())
                            || !(foreground.get("generation") instanceof Number generation)
                            || generation.longValue() != child.generation()
                            || !Objects.equals(rootOwner.rootDigest(), locator.rootDigest())) {
                        throw new Pending(
                                "Owned transcript purge pending: child writer or root generation is unresolved");
                    }
                    requireForegroundClosed(child.foreground(), rootOwner);
                }
                owner = child.transcript();
            } else {
                owner = records.latest("foreground-transcript-owner", locator.session(), Ownership.class)
                        .orElseThrow(() -> new Pending("Owned transcript purge pending: missing creation proof"));
                requireForegroundClosed(locator.session(), owner);
            }
            if (!Objects.equals(owner.rootDigest(), locator.rootDigest())
                    || !Objects.equals(owner.sourceId(), locator.sourceId())) {
                throw new Pending("Owned transcript purge pending: creation identity mismatch");
            }
            owners.put(locator.session(), owner);
        }
        qualifiedAction.run();
        final var digests = new LinkedHashMap<String, HashSet<String>>();
        selected.forEach(locator -> digests.computeIfAbsent(locator.session(), ignored -> new HashSet<>())
                .addAll(locator.recordDigests()));
        eventTargets.forEach(session -> digests.computeIfAbsent(session, ignored -> new HashSet<>()));
        for (final var entry : digests.entrySet()) {
            try {
                final var dispositions = new LinkedHashMap<String, Boolean>();
                events.values().stream()
                        .filter(event -> event.session().equals(entry.getKey()))
                        .forEach(event -> dispositions.put(event.eventDigest(), removeEvent.test(event)));
                store.redactClosedSession(
                        entry.getKey(), owners.get(entry.getKey()).directoryKey(), entry.getValue(), dispositions);
            } catch (final IOException | RuntimeException unsupported) {
                // Never include parser diagnostics or private transcript content in pending responses.
                throw new Pending("Owned transcript purge pending: unsafe or unsupported controlled representation");
            }
        }
    }

    private void requireForegroundClosed(final String session, final Ownership owner) {
        final var binding =
                records.latest("foreground-runtime", session, Map.class).orElse(Map.of());
        final var state = records.latest("foreground", session, Map.class).orElse(Map.of());
        if (!Objects.equals(owner.sourceId(), binding.get("source"))
                || !"closed".equals(state.get("state"))
                || !(state.get("generation") instanceof Number generation)
                || !gate.foregroundGenerationClosed(session, generation.longValue())) {
            throw new Pending("Owned transcript purge pending: foreground generation is not proven closed");
        }
    }

    /** A durable privacy operation is incomplete, not a revision conflict or proof of erasure. */
    public static final class Pending extends IllegalStateException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        private Pending(final String message) {
            super(message);
        }
    }

    @JsonModel
    public record Locator(
            String sourceId,
            String rootDigest,
            String session,
            String registrationDigest,
            List<String> recordDigests,
            boolean imported,
            LearningSources.Purpose purpose) {
        public Locator {
            recordDigests = List.copyOf(recordDigests);
        }
    }

    @JsonModel
    public record EventManifest(List<LearningSources.InvocationLocator> events) {
        public EventManifest {
            events = List.copyOf(events);
        }
    }

    @JsonModel
    public record Ownership(String rootDigest, String sourceId, String directoryKey) {}

    /** Original producer proof; closed receipt repeats this exact identity after descriptor close.
     * Generation zero references a creation-proven task root, otherwise a foreground generation.
     */
    @JsonModel
    public record ChildOwnership(Ownership transcript, String origin, String foreground, long generation) {}

    @JsonModel
    public record Manifest(List<Locator> locators, boolean overflow) {
        public Manifest {
            locators = List.copyOf(locators);
        }
    }

    @JsonModel
    public record TaskSelection(String specification, List<Locator> locators, boolean unresolved) {
        public TaskSelection {
            locators = List.copyOf(locators);
        }
    }

    @JsonModel
    public record TaskFinal(List<Locator> locators, List<LearningSources.InvocationLocator> events) {
        public TaskFinal {
            locators = List.copyOf(locators);
            events = List.copyOf(events);
        }
    }
}
