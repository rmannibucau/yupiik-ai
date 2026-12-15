/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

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
import java.util.List;
import java.util.Objects;

/** Task proof validator for the owned-session purge participant; never invents proof for old sessions. */
public final class BestieTaskTranscriptPurge {
    private final KnowledgeRecords records;
    private final FileSessionStore store;
    private final ServiceAdmissionGate gate;

    public BestieTaskTranscriptPurge(
            final KnowledgeRecords records, final FileSessionStore store, final ServiceAdmissionGate gate) {
        this.records = Objects.requireNonNull(records);
        this.store = Objects.requireNonNull(store);
        this.gate = Objects.requireNonNull(gate);
    }

    /** Call while holding the same service exclusion through ALL validation and physical rewrites. */
    public BestieOwnedSessionPurge.Ownership requireClosed(
            final BestieOwnedSessionPurge.Locator locator, final List<BestieOwnedSessionPurge.Locator> locators) {
        try (final var ignored = gate.exclusive()) {
            final var owner = records.latest("task-transcript-owner", locator.session(), Ownership.class)
                    .orElse(null);
            final var closed = records.latest("task-transcript-closed", locator.session(), Ownership.class)
                    .orElse(null);
            if (owner == null
                    || !owner.equals(closed)
                    || locator.imported()
                    || locator.purpose() != LearningSources.Purpose.TASK
                    || !SessionStorageLayout.isGeneratedSessionId(locator.session())
                    || !KnowledgeCatalog.claimDigest(store.dir().toString()).equals(locator.rootDigest())
                    || !owner.rootDigest().equals(locator.rootDigest())
                    || !owner.sourceId().equals(locator.sourceId())
                    || owner.directoryKey() == null
                    || owner.directoryKey().isBlank()
                    || owner.fileKey() == null
                    || owner.fileKey().isBlank()
                    || owner.invocation() == null
                    || owner.invocation().isBlank()
                    || locators.stream()
                            .anyMatch(other -> other.session().equals(locator.session())
                                    && (other.imported()
                                            || other.purpose() != LearningSources.Purpose.TASK
                                            || !other.sourceId().equals(locator.sourceId())))
                    || records.readEntries("learning-source", LearningSources.Registration.class).values().stream()
                            .anyMatch(other -> other.session().equals(locator.session())
                                    && (other.historical()
                                            || other.purpose() != LearningSources.Purpose.TASK
                                            || !other.id().equals(locator.sourceId())))) {
                throw new IllegalStateException(
                        "Owned task transcript purge pending: missing, live or aliased creation proof");
            }
            try {
                final var directory =
                        store.sessionDir(locator.session()).toAbsolutePath().normalize();
                final var attributes =
                        Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!directory.toRealPath().equals(directory)
                        || !attributes.isDirectory()
                        || attributes.fileKey() == null
                        || !owner.directoryKey().equals(attributes.fileKey().toString())) {
                    throw new IllegalStateException("Task creation directory changed");
                }
            } catch (final IOException failure) {
                throw new IllegalStateException("Task creation directory unavailable", failure);
            }
            return new BestieOwnedSessionPurge.Ownership(owner.rootDigest(), owner.sourceId(), owner.directoryKey());
        }
    }

    /** A task-derived child requires the root locator AND its actual resource-drained closure. */
    public void requireChildRootClosed(
            final BestieOwnedSessionPurge.ChildOwnership child, final List<BestieOwnedSessionPurge.Locator> locators) {
        final var root = locators.stream()
                .filter(locator -> locator.session().equals(child.foreground())
                        && locator.purpose() == LearningSources.Purpose.TASK
                        && !locator.imported())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing task root locator"));
        final var owner = requireClosed(root, locators);
        if (child.generation() != 0
                || !owner.rootDigest().equals(child.transcript().rootDigest())) {
            throw new IllegalStateException("Task child root identity changed");
        }
    }

    /** Non-content creation identity. Closure repeats this EXACT proof after the sole append descriptor closes. */
    @JsonModel
    public record Ownership(
            String rootDigest, String sourceId, String directoryKey, String invocation, String fileKey) {}
}
