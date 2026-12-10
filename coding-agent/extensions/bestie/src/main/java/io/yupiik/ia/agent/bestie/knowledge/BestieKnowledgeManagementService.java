/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;

/**
 * Model-free owner management boundary shared by authenticated adapters. No provider, tools, source
 * writers or learner dispatch are reachable here. The adapter authenticates the owner, checks its
 * management capability and CSRF/origin, and constructs OwnerIntent from the current explicit action
 * (never from transcript/model metadata). This is an application API, not a model tool schema.
 *
 * Request IDs are stable across retries. Intent and completion receipts contain hashes/IDs only and
 * are independent of purgeable content. After a lost acknowledgment, resend identical arguments;
 * pending operations require the caller's current journal revision. Completed retries return the
 * original receipt even after further mutations, subject to controlled-copy cleanup proof for purge
 * operations (legacy receipts without that proof are refused). Reusing an ID with different arguments
 * is rejected.
 */
public final class BestieKnowledgeManagementService {
    private static final String INTENT = "knowledge-management-intent";
    private static final String RECEIPT = "knowledge-management-receipt";
    private final KnowledgeRecords records;
    private final BestieKnowledgeService knowledge;
    private final LearningSources sources;
    private final Runnable reconcileControlledCopies;
    private final BestieOwnedSessionPurge transcripts;

    /** The owning projection service must finish durable cleanup before a purge is acknowledged. */
    public BestieKnowledgeManagementService(
            final KnowledgeRecords records,
            final BestieKnowledgeService knowledge,
            final LearningSources sources,
            final Runnable reconcileControlledCopies,
            final BestieOwnedSessionPurge transcripts) {
        this.records = Objects.requireNonNull(records);
        this.knowledge = Objects.requireNonNull(knowledge);
        this.sources = Objects.requireNonNull(sources);
        this.reconcileControlledCopies = Objects.requireNonNull(reconcileControlledCopies);
        this.transcripts = Objects.requireNonNull(transcripts);
    }

    public Receipt importMarkdown(
            final OwnerIntent owner,
            final long expectedRevision,
            final BestieKnowledgeService.TrustedImport selected,
            final KnowledgePolicy policy,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        Objects.requireNonNull(owner, "Explicit owner intent required");
        require(owner.authenticatedAction().equals(selected.authenticatedAction()), "Import action mismatch");
        final var target = BestieKnowledgeService.identity(selected.kind(), selected.scope(), selected.body());
        return apply(
                owner,
                expectedRevision,
                "import-markdown",
                target,
                List.of(selected, policy, destination),
                false,
                false,
                revision -> knowledge.importMarkdown(mutation(owner), revision, selected, policy, destination, now));
    }

    /** Explicit selection plus acknowledgment of unknown historical opt-outs; does not enable learning. */
    public Receipt importHistorical(
            final OwnerIntent owner,
            final long expectedRevision,
            final LearningSources.Setup setup,
            final Path root,
            final String session,
            final String project) {
        require(setup.historicalUncertaintyAcknowledged(), "Explicit historical uncertainty approval required");
        final var target = KnowledgeCatalog.claimDigest(setup.rootId() + "\n" + session);
        return apply(
                owner,
                expectedRevision,
                "import-historical",
                target,
                List.of(
                        setup.rootId(),
                        setup.authorizationRevision(),
                        setup.policy(),
                        setup.enabled(),
                        setup.historicalUncertaintyAcknowledged(),
                        root.toString(),
                        session,
                        project),
                false,
                false,
                revision -> sources.importHistorical(mutation(owner), revision, setup, root, session, project));
    }

    public Receipt review(
            final OwnerIntent owner,
            final long expectedRevision,
            final String itemId,
            final boolean accept,
            final KnowledgePolicy.Destination destination,
            final Instant now) {
        return apply(
                owner,
                expectedRevision,
                "review",
                itemId,
                List.of(itemId, accept, destination),
                false,
                false,
                revision -> knowledge.review(mutation(owner), revision, itemId, accept, destination, now));
    }

    /**
     * Deletes canonical journal content and journal-registered dependencies, including pins/backups.
     * Not a product-wide filesystem deletion guarantee: external projections/caches/workers must be
     * invalidated by their owning adapters. Imported YCA transcripts, provider logs and owner exports
     * are not deleted. Content deletion does not confirm termination or resolve external effects.
     */
    public Receipt forget(final OwnerIntent owner, final long expectedRevision, final String itemId) {
        return apply(
                owner,
                expectedRevision,
                "forget",
                itemId,
                List.of(itemId),
                true,
                true,
                revision -> knowledge.forget(mutation(owner), revision, itemId));
    }

    /** Permanent source fence, optionally deleting its journal-controlled content and descendants. */
    public Receipt revokeSource(
            final OwnerIntent owner,
            final long expectedRevision,
            final String sourceId,
            final boolean purgeControlledCopies) {
        return apply(
                owner,
                expectedRevision,
                "revoke-source",
                sourceId,
                List.of(sourceId, purgeControlledCopies),
                true,
                purgeControlledCopies,
                revision -> {
                    if (!mutated(owner)) {
                        sources.revoke(mutation(owner), revision, sourceId);
                    }
                    if (purgeControlledCopies) {
                        final var digests = records.entries("learning-source").stream()
                                .filter(e -> e.entityId().equals(sourceId) && records.available(e))
                                .flatMap(e -> e.digests().stream())
                                .distinct()
                                .sorted()
                                .toList();
                        for (var offset = 0; offset < digests.size(); offset += 256) {
                            records.purge(
                                    KnowledgeRecords.transaction(),
                                    records.revision(),
                                    Set.copyOf(digests.subList(offset, Math.min(offset + 256, digests.size()))));
                        }
                    }
                });
    }

    private Receipt apply(
            final OwnerIntent owner,
            final long expectedRevision,
            final String operation,
            final String target,
            final Object arguments,
            final boolean resume,
            final boolean purge,
            final LongConsumer action) {
        return transcripts.exclusive(
                () -> applyExclusive(owner, expectedRevision, operation, target, arguments, resume, purge, action));
    }

    private Receipt applyExclusive(
            final OwnerIntent owner,
            final long expectedRevision,
            final String operation,
            final String target,
            final Object arguments,
            final boolean resume,
            final boolean purge,
            final LongConsumer action) {
        Objects.requireNonNull(owner, "Explicit owner intent required");
        require(target != null && !target.isBlank(), "Missing target");
        final var id = KnowledgeCatalog.claimDigest(owner.requestId());
        final var intent = new Intent(
                operation,
                target,
                records.fingerprint(arguments),
                KnowledgeCatalog.claimDigest(owner.authenticatedAction()));
        final var previous = records.latest(INTENT, id, Intent.class);
        final long revision;
        if (previous.isPresent()) {
            require(previous.get().equals(intent), "Management request identity reused");
            revision = expectedRevision;
        } else {
            revision = records.commit(
                            KnowledgeCatalog.claimDigest("intent:" + id), expectedRevision, INTENT, id, intent)
                    .sequence();
        }
        final var completed = records.latest(RECEIPT, id, Receipt.class);
        if (completed.isPresent()) {
            if (purge) {
                records.purgeExcludedCoordinatorContent();
                records.purgeUncommittedContent();
                transcripts.requireComplete(id);
            }
            return completed.get();
        }
        if (resume || !mutated(owner)) {
            // Validate the whole owner mutation against the caller's snapshot, not a silently rebased view.
            require(records.revision() == revision, "Stale management revision; reload before retry");
            final var mutationRevision =
                    purge ? transcripts.prepare(id, previous.isPresent() && mutated(owner), revision) : revision;
            action.accept(mutationRevision);
        }
        if (purge) {
            records.purgeExcludedCoordinatorContent();
            records.purgeUncommittedContent();
            // No completion receipt is committed when an owning participant fails. The
            // durable intent/exclusions survive, and an identical pending retry reconciles
            // again using the caller's current revision rather than replaying paid work.
            reconcileControlledCopies.run();
            transcripts.requireComplete(id);
        }
        final var receipt = new Receipt(id, operation, target, records.revision());
        records.commit(
                KnowledgeCatalog.claimDigest("receipt:" + id), receipt.committedRevision(), RECEIPT, id, receipt);
        return receipt;
    }

    private String mutation(final OwnerIntent owner) {
        return KnowledgeCatalog.claimDigest("manage:" + owner.requestId());
    }

    private boolean mutated(final OwnerIntent owner) {
        return List.of("canonical-publication", "learning-source", "learning-source-revocation").stream()
                .flatMap(kind -> records.entries(kind).stream())
                .anyMatch(e -> e.transactionId().equals(mutation(owner)));
    }

    public record OwnerIntent(String requestId, String authenticatedAction) {
        public OwnerIntent {
            require(
                    requestId != null && !requestId.isBlank() && requestId.length() <= 128,
                    "Stable management request identity required");
            require(
                    authenticatedAction != null
                            && !authenticatedAction.isBlank()
                            && authenticatedAction.length() <= 128,
                    "Authenticated current owner action required");
        }
    }

    @JsonModel
    public record Intent(String operation, String targetId, String argumentDigest, String ownerActionDigest) {}

    /** committedRevision is the durable outcome revision before the independent completion receipt. */
    @JsonModel
    public record Receipt(String requestId, String operation, String targetId, long committedRevision) {}
}
