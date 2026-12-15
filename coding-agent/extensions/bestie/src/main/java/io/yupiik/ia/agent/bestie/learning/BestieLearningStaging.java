/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Temporary private immutable journal blobs, not another storage or authorization authority. */
public final class BestieLearningStaging {
    private static final String CONTENT = "learner-staging";
    private static final String MANIFEST = "learner-staging-manifest";
    private final KnowledgeRecords records;
    private final JsonMapper mapper;

    public BestieLearningStaging(final KnowledgeRecords records, final JsonMapper mapper) {
        this.records = records;
        this.mapper = mapper;
    }

    public String freeze(
            final BestieLearningService.Request request,
            final Set<String> parents,
            final long started,
            final long deadline) {
        require(debt().size() < 32, "Staging request capacity exhausted");
        require(
                (request.instructions() + request.evidence() + request.catalogContext())
                                .getBytes(StandardCharsets.UTF_8)
                                .length
                        <= 6000,
                "Staging input capacity exhausted");
        final var id = KnowledgeRecords.transaction();
        final var frozen = new Frozen(id, request, parents.stream().sorted().toList());
        final var bytes = mapper.toString(frozen).getBytes(StandardCharsets.UTF_8).length;
        // Existing 6000-byte input ceiling, allowing bounded nested JSON escaping/metadata.
        require(bytes <= 8 * 6000, "Staging serialized capacity exhausted");
        require(parents.size() <= 255 && started < deadline, "Invalid staging dependencies/lifetime");
        final var maximumLifetime = request.accountingPolicy() == null
                ? Duration.ofMinutes(15).toMillis()
                : Math.multiplyExact(request.accountingPolicy().maxBatchSeconds(), 1000);
        require(deadline <= Math.addExact(started, maximumLifetime), "Staging lifetime exceeds batch bound");
        final var manifest = new Manifest(id, records.fingerprint(frozen), bytes, started, deadline, false);
        // Debt precedes even a lost PUT acknowledgment. No source paths, text, policy or diagnostics.
        records.commit(KnowledgeRecords.transaction(), records.revision(), MANIFEST, id, manifest);
        records.commitDependent(id, records.revision(), CONTENT, id, frozen, parents);
        return id;
    }

    public Frozen read(final String id, final long now) {
        final var manifest = records.latest(MANIFEST, id, Manifest.class).orElseThrow();
        require(
                !manifest.cleaned() && now >= manifest.started() && now < manifest.deadline(),
                "Staging lifetime expired");
        require(!records.exclusions().contains(manifest.digest()), "Staged content excluded");
        final var frozen = records.latest(CONTENT, id, Frozen.class).orElseThrow();
        require(records.fingerprint(frozen).equals(manifest.digest()), "Staged identity changed");
        require(frozen.parents().stream().noneMatch(records.exclusions()::contains), "Staged input excluded");
        return frozen;
    }

    /** All unfinished manifests are visible without decoding sensitive blobs. */
    public List<Manifest> debt() {
        final var view = records.readView(Set.of(MANIFEST));
        final var latest = new LinkedHashMap<String, Manifest>();
        view.entries(MANIFEST).forEach(e -> latest.put(e.entityId(), view.read(e, Manifest.class)));
        return latest.values().stream().filter(m -> !m.cleaned()).toList();
    }

    /** Caller holds the learner gate. Abandoned work is deleted, never replayed or reauthorized. */
    public void cleanup() {
        final var pending = debt();
        require(pending.size() <= 32, "Staging cleanup capacity exhausted");
        for (final var manifest : pending) {
            final var committed = records.entries(CONTENT).stream()
                    .anyMatch(e ->
                            e.entityId().equals(manifest.id()) && e.digests().contains(manifest.digest()));
            if (committed && !records.exclusions().contains(manifest.digest())) {
                records.purge(KnowledgeRecords.transaction(), records.revision(), Set.of(manifest.digest()));
            } else if (!committed) {
                // The journal owns final-name preparations and interrupted purge recovery too.
                records.purgeUncommittedContent();
            }
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    MANIFEST,
                    manifest.id(),
                    new Manifest(
                            manifest.id(),
                            manifest.digest(),
                            manifest.bytes(),
                            manifest.started(),
                            manifest.deadline(),
                            true));
        }
    }

    @JsonModel
    public record Frozen(String id, BestieLearningService.Request request, List<String> parents) {
        public Frozen {
            parents = List.copyOf(parents);
        }
    }

    @JsonModel
    public record Manifest(String id, String digest, int bytes, long started, long deadline, boolean cleaned) {}
}
