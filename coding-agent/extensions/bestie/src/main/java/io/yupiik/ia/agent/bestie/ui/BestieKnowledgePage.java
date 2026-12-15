/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;

import io.yupiik.ia.agent.bestie.bootstrap.BestieRememberAuthority;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieOwnedSessionPurge;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** Model-free canonical inspection and explicit owner management; never an inferred-learning authority. */
public final class BestieKnowledgePage implements BestieUiComposition.Knowledge {
    private static final String INTENT = "management-remember-intent";
    private static final String RECEIPT = "management-remember-receipt";
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private final BestieKnowledgeService knowledge;
    private final KnowledgeRecords records;
    private final Clock clock;
    private final BestieRememberAuthority authority;
    private final BestieKnowledgeManagementService management;
    private final ReentrantLock rememberAdmission = new ReentrantLock();

    public BestieKnowledgePage(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final BestieRememberAuthority authority) {
        this(knowledge, records, clock, authority, null);
    }

    public BestieKnowledgePage(
            final BestieKnowledgeService knowledge,
            final KnowledgeRecords records,
            final Clock clock,
            final BestieRememberAuthority authority,
            final BestieKnowledgeManagementService management) {
        this.knowledge = Objects.requireNonNull(knowledge);
        this.records = Objects.requireNonNull(records);
        this.clock = Objects.requireNonNull(clock);
        this.authority = Objects.requireNonNull(authority);
        this.management = management;
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String target) {
        Objects.requireNonNull(owner);
        final var revision = records.revision();
        final var current = knowledge.current();
        final var rows = new ArrayList<>(current.values().stream()
                .filter(document -> target.isEmpty() || target.equals(document.id()))
                .sorted(Comparator.comparing(BestieKnowledgeService.Document::id))
                .limit(200)
                .map(document -> row(document, revision, !target.isEmpty()))
                .toList());
        final var documentCount = rows.size();
        if (management != null) {
            final var revokedSources = records.entries("learning-source-revocation").stream()
                    .map(entry -> entry.entityId())
                    .collect(toSet());
            sources().values().stream()
                    .filter(source -> target.isEmpty() || target.equals("source-" + source.id()))
                    .sorted(Comparator.comparing(LearningSources.Registration::id))
                    .limit(512)
                    .map(source -> sourceRow(source, revision, revokedSources))
                    .forEach(rows::add);
        }
        if (records.revision() != revision) {
            return CompletableFuture.completedFuture(new BestieManagement.View(
                    "knowledge",
                    Long.toString(revision),
                    "stale",
                    "Knowledge changed during inspection; refresh before using this observation.",
                    List.of(),
                    List.of()));
        }
        final var message = "Canonical knowledge; destination compatibility is checked at runtime."
                + " Remember uses target new (or empty), explicit consent and input text, scope,"
                + " dataPolicy (configured name), modelRef (exact $provider/model). Both command revisions"
                + " must equal this journal revision. No inferred learning is authorized. "
                + (management == null
                        ? "Import, review, source revocation and Forget are unavailable. "
                        : "Import accepts literal Markdown or an explicitly selected historical session under"
                                + " existing controller-owned source metadata. Historical opt-outs are unknown"
                                + " and require a separate acknowledgment; no learning is started. Accept/Reject"
                                + " require the configured dataPolicy and modelRef. Source revocation"
                                + " permanently fences the exact source, not its shared named policy. Optional"
                                + " source purge and Forget delete journal-controlled content and registered"
                                + " dependent copies; it does not delete imported source transcripts or"
                                + " establish process termination. ")
                + (target.isEmpty() && current.size() > documentCount
                        ? "Showing the first 200 of " + current.size() + " current records."
                        : current.size() + " current records.");
        return CompletableFuture.completedFuture(new BestieManagement.View(
                "knowledge",
                Long.toString(revision),
                !target.isEmpty() && rows.isEmpty() ? "not-found" : "ready",
                message,
                rows,
                target.isEmpty()
                        ? management == null
                                ? List.of(BestieManagement.Action.REMEMBER)
                                : List.of(BestieManagement.Action.REMEMBER, BestieManagement.Action.IMPORT)
                        : List.of()));
    }

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(command);
        if (!"knowledge".equals(command.page())
                || command.action() != BestieManagement.Action.REMEMBER && management == null) {
            return CompletableFuture.completedFuture(new BestieManagement.Result(
                    "unavailable",
                    "Knowledge management is unavailable; no additional authority is granted.",
                    Map.of()));
        }
        try {
            return CompletableFuture.completedFuture(
                    switch (command.action()) {
                        case REMEMBER -> rememberAdmitted(owner, command);
                        case FORGET -> forget(owner, command);
                        case IMPORT, ACCEPT, REJECT, REVOKE_SOURCE -> manage(owner, command);
                        default ->
                            new BestieManagement.Result(
                                    "unavailable", "This knowledge action is not supported.", Map.of());
                    });
        } catch (final IllegalArgumentException | SecurityException denied) {
            return CompletableFuture.completedFuture(new BestieManagement.Result(
                    "denied",
                    "Knowledge action denied: consent, exact input, revisions and current trusted authority"
                            + " are required.",
                    Map.of()));
        } catch (final BestieOwnedSessionPurge.Pending pending) {
            return CompletableFuture.completedFuture(new BestieManagement.Result(
                    "incomplete",
                    "Canonical use is fenced, but owned transcript cleanup remains pending. "
                            + "Transcript deletion and process/effect closure are not confirmed. "
                            + "Keep the same request identity when inspecting or retrying this operation.",
                    Map.of("cleanup", "owned-transcripts", "completion", "unconfirmed")));
        } catch (final IllegalStateException conflict) {
            return CompletableFuture.completedFuture(new BestieManagement.Result(
                    "conflict",
                    "Knowledge action could not complete. Refresh; retry the identical request to inspect"
                            + " its receipt.",
                    Map.of()));
        }
    }

    private BestieManagement.Result rememberAdmitted(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        // A locally executing request is not an abandoned durable intent. Do not let
        // duplicate deliveries inspect its intermediate state as crash recovery.
        // Other instances/processes remain subject to the journal's CAS and receipts.
        if (!rememberAdmission.tryLock()) {
            throw new IllegalStateException("Remember publication is in progress");
        }
        try {
            return remember(owner, command);
        } finally {
            rememberAdmission.unlock();
        }
    }

    /** Same owner-visible catalog as the knowledge page; project only IDs, never bodies or provenance. */
    BestieTaskChoices.KnowledgeChoices taskChoices() {
        final var revision = records.revision();
        final var now = clock.instant();
        final var entries = knowledge.current().values().stream()
                .filter(document -> document.state() == BestieKnowledgeService.State.ACTIVE)
                .filter(document -> now.isBefore(document.policy().retainUntil()))
                .collect(groupingBy(
                        BestieKnowledgeService.Document::kind, mapping(BestieKnowledgeService.Document::id, toList())));
        final var revoked = management == null
                ? Set.<String>of()
                : records.entries("learning-source-revocation").stream()
                        .map(entry -> entry.entityId())
                        .collect(toSet());
        final var sourceIds = management == null
                ? List.<String>of()
                : sources().values().stream()
                        .filter(source -> source.eligible() && !revoked.contains(source.id()))
                        .filter(source -> now.isBefore(source.policy().retainUntil()))
                        .map(LearningSources.Registration::id)
                        .toList();
        // Never offer a mix of metadata across an intervening forget or source revocation.
        return records.revision() == revision
                ? new BestieTaskChoices.KnowledgeChoices(entries, sourceIds)
                : BestieTaskChoices.KnowledgeChoices.EMPTY;
    }

    private Map<String, LearningSources.Registration> sources() {
        final var entries = records.entries("learning-source");
        // Decode all live history as before, but with no per-record recovery. Excluded
        // latest versions must not resurrect older registrations.
        final var live = records.readEntries("learning-source", LearningSources.Registration.class);
        final var sources = new LinkedHashMap<String, LearningSources.Registration>();
        for (final var entry : entries) {
            final var source = live.get(entry);
            if (source == null) {
                sources.remove(entry.entityId());
            } else {
                sources.put(entry.entityId(), source);
            }
        }
        return sources;
    }

    private boolean revoked(final String id) {
        return records.entries("learning-source-revocation").stream().anyMatch(entry -> id.equals(entry.entityId()));
    }

    private BestieManagement.Row sourceRow(
            final LearningSources.Registration source, final long revision, final Set<String> revokedSources) {
        final var fields = new LinkedHashMap<String, Object>();
        fields.put("kind", "learning-source");
        fields.put("rootId", authority.safeText(source.rootId()) ? source.rootId() : "<redacted>");
        fields.put("eligible", source.eligible());
        fields.put("revoked", revokedSources.contains(source.id()));
        fields.put("historical", source.historical());
        fields.put("historicalOptOuts", source.historical() ? "unknown" : "runtime-registered");
        fields.put("retainUntil", source.policy().retainUntil().toString());
        if (authority.safeText(source.session()) && authority.safeText(source.project())) {
            fields.put("session", source.session());
            fields.put("project", source.project());
        }
        return new BestieManagement.Row(
                "source-" + source.id(),
                Long.toString(revision),
                "Registered learning source " + source.id(),
                fields,
                List.of(BestieManagement.Action.REVOKE_SOURCE));
    }

    private long expected(final BestieManagement.Command command) {
        final var expected = Long.parseLong(command.expectedRevision());
        require(
                expected >= 0
                        && Long.toString(expected).equals(command.expectedRevision())
                        && command.expectedRevision().equals(command.targetRevision()),
                "Exact journal revisions required");
        return expected;
    }

    private BestieKnowledgeManagementService.OwnerIntent ownerIntent(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        return new BestieKnowledgeManagementService.OwnerIntent(
                records.fingerprint(List.of(owner.id(), command.requestId())),
                records.fingerprint(List.of(
                        owner.id(),
                        command.page(),
                        command.action().name(),
                        command.target(),
                        command.expectedRevision(),
                        command.targetRevision(),
                        command.requestId(),
                        command.consent(),
                        command.input())));
    }

    private BestieManagement.Result manage(final BestieManagement.Owner owner, final BestieManagement.Command command) {
        require(command.consent(), "Explicit current owner consent required");
        final var expected = expected(command);
        final var intent = ownerIntent(owner, command);
        if (command.action() == BestieManagement.Action.REVOKE_SOURCE) {
            require(
                    command.input().keySet().equals(Set.of("purgeControlledCopies"))
                            && command.input().get("purgeControlledCopies") instanceof Boolean,
                    "Exact source revocation fields required");
            require(command.target().startsWith("source-"), "Registered source identity required");
            final var id = command.target().substring("source-".length());
            // Purged metadata can disappear; the durable source fence still identifies a completed retry.
            require(sources().containsKey(id) || revoked(id), "Unknown controller-owned source");
            return receipt(
                    management.revokeSource(
                            intent, expected, id, (Boolean) command.input().get("purgeControlledCopies")),
                    "revoked",
                    "Exact source permanently fenced. Optional purge affects journal-controlled copies only;"
                            + " original transcripts, provider logs and external backups remain unchanged.");
        }
        final var importing = command.action() == BestieManagement.Action.IMPORT;
        final var historical = importing && "historical".equals(command.input().get("type"));
        final var keys = importing
                ? historical
                        ? Set.of(
                                "type",
                                "templateSource",
                                "session",
                                "historicalUncertaintyAcknowledged",
                                "dataPolicy",
                                "modelRef")
                        : Set.of("type", "kind", "text", "scope", "applicability", "dataPolicy", "modelRef")
                : Set.of("dataPolicy", "modelRef");
        require(command.input().keySet().equals(keys), "Exact knowledge action fields required");
        if (importing) {
            require(command.target().isEmpty() || "new".equals(command.target()), "Import creates its own identity");
            require(historical || "markdown".equals(command.input().get("type")), "Unknown import type");
        }
        final var now = clock.instant();
        final var selection = authority.resolve(
                text(command.input(), "dataPolicy", 128), text(command.input(), "modelRef", 512), now);
        final var reservationKind = "management-knowledge-action";
        final var saved = records.latest(reservationKind, intent.requestId(), Object.class)
                .map(v -> object(v));
        saved.ifPresent(value ->
                require(intent.authenticatedAction().equals(value.get("actionDigest")), "Request identity reused"));
        final var operationTime =
                saved.map(value -> Instant.parse((String) value.get("instant"))).orElse(now);
        BestieKnowledgeService.TrustedImport markdown = null;
        LearningSources.Registration template = null;
        BestieKnowledgeService.Document document = null;
        if (historical) {
            require(
                    Boolean.TRUE.equals(command.input().get("historicalUncertaintyAcknowledged")),
                    "Historical opt-out uncertainty must be acknowledged");
            final var templateId = text(command.input(), "templateSource", 128);
            require(templateId.startsWith("source-"), "Select a registered source template");
            template = sources().get(templateId.substring("source-".length()));
            require(
                    template != null && !revoked(template.id()) && template.eligible(),
                    "Current source template denied");
            require(
                    knowledge.permits(template.policy(), selection.destination(), KnowledgePolicy.Use.LEARN, now)
                            && knowledge.permits(
                                    template.policy(), selection.destination(), KnowledgePolicy.Use.REUSE, now),
                    "Historical source policy denies route");
            final var session = text(command.input(), "session", 64);
            require(
                    SESSION.matcher(session).matches() && authority.safeText(session),
                    "Bounded session identity required");
            require(
                    !revoked(KnowledgeCatalog.claimDigest(template.rootId() + "\n" + session)),
                    "Historical source is revoked");
        } else if (importing) {
            for (final var field : List.of("text", "scope", "applicability")) {
                require(
                        authority.safeText(text(
                                command.input(),
                                field,
                                field.equals("text") ? 16384 : field.equals("scope") ? 256 : 1024)),
                        "Secret-bearing import denied");
            }
            markdown = new BestieKnowledgeService.TrustedImport(
                    intent.authenticatedAction(),
                    "owner-markdown-" + intent.requestId(),
                    BestieKnowledgeService.Kind.valueOf(text(command.input(), "kind", 16)),
                    text(command.input(), "scope", 256),
                    text(command.input(), "text", 16384),
                    text(command.input(), "applicability", 1024));
            final var existing = knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(markdown.kind(), markdown.scope(), markdown.body()));
            require(
                    existing == null
                            || existing.state() == BestieKnowledgeService.State.ACTIVE
                                    && knowledge.permits(existing, selection.destination(), now),
                    "Existing import is no longer usable");
        } else {
            document = knowledge.current().get(command.target());
            require(
                    document != null && knowledge.permits(document, selection.destination(), now),
                    "Current document restrictions deny review");
            require(
                    saved.isPresent() || document.state() == BestieKnowledgeService.State.PROPOSED,
                    "Not a pending proposal");
        }
        authority.revalidate(selection);
        final long revision;
        if (saved.isEmpty()) {
            // Persist the operation instant once. A fresh wall clock must never change the service replay
            // fingerprint.
            revision = records.commit(
                            KnowledgeCatalog.claimDigest("km-ui:" + intent.requestId()),
                            expected,
                            reservationKind,
                            intent.requestId(),
                            Map.of("actionDigest", intent.authenticatedAction(), "instant", operationTime.toString()))
                    .sequence();
        } else {
            revision = expected;
        }
        authority.revalidate(selection);
        if (historical) {
            require(
                    !revoked(template.id())
                            && knowledge.permits(
                                    template.policy(),
                                    selection.destination(),
                                    KnowledgePolicy.Use.LEARN,
                                    clock.instant()),
                    "Historical source changed before registration");
            return receipt(
                    management.importHistorical(
                            intent,
                            revision,
                            new LearningSources.Setup(
                                    template.rootId(),
                                    selection.configurationRevision(),
                                    new KnowledgePolicy(template.policy().bindings().stream()
                                            .map(binding -> new KnowledgePolicy.Binding(
                                                    binding.policyId(),
                                                    binding.revision(),
                                                    List.of(selection.destination()),
                                                    binding.learningAllowed(),
                                                    binding.reusable(),
                                                    binding.retainUntilEpochMilli()))
                                            .toList()),
                                    true,
                                    true),
                            Path.of(template.root()),
                            text(command.input(), "session", 64),
                            template.project()),
                    "imported",
                    "Historical session registered with explicit unknown-opt-out acknowledgment and retained"
                            + " source restrictions. No learning/model was started; original transcript is"
                            + " unchanged.");
        }
        if (importing) {
            require(
                    authority.safeText(markdown.body())
                            && authority.safeText(markdown.scope())
                            && authority.safeText(markdown.applicability()),
                    "Secret inventory changed before import");
            return receipt(
                    management.importMarkdown(
                            intent, revision, markdown, selection.policy(), selection.destination(), operationTime),
                    "imported",
                    "Literal Markdown imported as unverified knowledge. No file was read or executed and no"
                            + " model was invoked.");
        }
        require(
                knowledge.permits(document, selection.destination(), clock.instant()),
                "Document restrictions changed before review");
        return receipt(
                management.review(
                        intent,
                        revision,
                        document.id(),
                        command.action() == BestieManagement.Action.ACCEPT,
                        selection.destination(),
                        operationTime),
                command.action() == BestieManagement.Action.ACCEPT ? "accepted" : "rejected",
                "Human review recorded without fabricating verification or broadening source disclosure."
                        + " No model was invoked.");
    }

    private BestieManagement.Result receipt(
            final BestieKnowledgeManagementService.Receipt receipt, final String status, final String message) {
        return new BestieManagement.Result(
                status,
                message,
                Map.of(
                        "targetId",
                        receipt.targetId(),
                        "receiptId",
                        receipt.requestId(),
                        "committedRevision",
                        receipt.committedRevision()));
    }

    private BestieManagement.Result forget(final BestieManagement.Owner owner, final BestieManagement.Command command) {
        require(command.consent(), "Explicit human forget consent required");
        require(
                !command.target().isBlank() && command.input().isEmpty(),
                "Forget requires only an exact item identity");
        final var expected = Long.parseLong(command.expectedRevision());
        require(
                expected >= 0
                        && Long.toString(expected).equals(command.expectedRevision())
                        && command.expectedRevision().equals(command.targetRevision()),
                "Exact journal revisions required");
        final var request = records.fingerprint(List.of(owner.id(), command.requestId()));
        final var action = records.fingerprint(List.of(
                owner.id(),
                command.page(),
                command.action().name(),
                command.target(),
                command.expectedRevision(),
                command.targetRevision(),
                command.requestId(),
                command.consent(),
                command.input()));
        final var receipt = management.forget(
                new BestieKnowledgeManagementService.OwnerIntent(request, action), expected, command.target());
        return new BestieManagement.Result(
                "forgotten",
                "Canonical journal content and registered dependent copies were purged. Imported source"
                        + " files and external copies are unchanged; worker termination and external effects"
                        + " remain independent.",
                Map.of(
                        "itemId",
                        receipt.targetId(),
                        "receiptId",
                        receipt.requestId(),
                        "committedRevision",
                        receipt.committedRevision()));
    }

    private BestieManagement.Result remember(
            final BestieManagement.Owner owner, final BestieManagement.Command command) {
        require(command.consent(), "Explicit human remember consent required");
        require(
                command.target().isEmpty() || "new".equals(command.target()),
                "Remember creates a canonical identity, not a client-selected target");
        require(
                command.input().keySet().equals(Set.of("text", "scope", "dataPolicy", "modelRef")),
                "Only literal remember input and configured policy/route names are accepted");
        final var text = text(command.input(), "text", 16384);
        final var scope = text(command.input(), "scope", 256);
        require(authority.safeText(text) && authority.safeText(scope), "Secret-bearing remember input denied");
        final var policyId = text(command.input(), "dataPolicy", 128);
        final var modelRef = text(command.input(), "modelRef", 512);
        final var expected = Long.parseLong(command.expectedRevision());
        require(
                expected >= 0
                        && Long.toString(expected).equals(command.expectedRevision())
                        && command.expectedRevision().equals(command.targetRevision()),
                "Exact journal revisions required");
        final var key = records.fingerprint(List.of(owner.id(), command.requestId()));
        final var inputDigest = records.fingerprint(List.of(
                owner.id(),
                command.page(),
                command.action().name(),
                command.target(),
                command.expectedRevision(),
                command.targetRevision(),
                command.requestId(),
                command.consent(),
                text,
                scope,
                policyId,
                modelRef));
        final var intent = records.latest(INTENT, key, Object.class).map(v -> object(v));
        if (intent.isPresent()) {
            require(inputDigest.equals(intent.orElseThrow().get("inputDigest")), "Request identity reused");
        }
        final var now = clock.instant();
        final var selection = authority.resolve(policyId, modelRef, now);
        require(
                selection.policy().permits(selection.destination(), KnowledgePolicy.Use.REUSE, now),
                "Current source policy denies remember");
        if (intent.isPresent()) {
            final var receipt = records.latest(RECEIPT, key, Object.class).map(v -> object(v));
            if (receipt.isPresent()) {
                final var value = receipt.orElseThrow();
                require(inputDigest.equals(value.get("inputDigest")), "Receipt input mismatch");
                return result((String) value.get("status"), (String) value.get("itemId"), selection);
            }
            // Recover publication after a crash between canonical commit and receipt. Never replay
            // writes.
            final var publication = records.entries("canonical-publication").stream()
                    .filter(e -> e.transactionId().equals(KnowledgeCatalog.claimDigest("kr-p-" + key)))
                    .findFirst();
            if (publication.isPresent()) {
                final var saved = records.read(publication.orElseThrow(), BestieKnowledgeService.Publication.class);
                require(
                        saved.assessment().equals("human-" + key)
                                && saved.documents().size() == 1,
                        "Publication authority mismatch");
                return result("saved", saved.documents().getFirst().id(), selection);
            }
            return new BestieManagement.Result(
                    "incomplete",
                    "Request was reserved but has no recoverable result. No write was replayed; refresh and"
                            + " use a new request identity.",
                    Map.of());
        }
        require(records.revision() == expected, "Stale journal revision");
        authority.revalidate(selection);
        // Only hashes are retained outside the canonical publication, not another copy of the human
        // text.
        final var reserved = records.commit(
                KnowledgeCatalog.claimDigest("kr-i-" + key), expected, INTENT, key, Map.of("inputDigest", inputDigest));
        authority.revalidate(selection);
        require(authority.safeText(text) && authority.safeText(scope), "Secret inventory changed before publication");
        final var saved = knowledge.remember(
                KnowledgeCatalog.claimDigest("kr-p-" + key),
                reserved.sequence(),
                new BestieKnowledgeService.HumanInstruction(key, text, scope),
                selection.policy(),
                selection.destination(),
                now);
        final var status = saved.outcome().name().toLowerCase(Locale.ROOT).replace('_', '-');
        final var result = result(status, saved.itemId(), selection);
        // Canonical publication can include independent non-content lineage witnesses. Its
        // committed sequence, not an assumed one-record increment or a fresh arbitrary revision,
        // fences this receipt against unrelated concurrent mutations.
        final var committedRevision = saved.outcome() == BestieKnowledgeService.Outcome.SAVED
                ? records.entries("canonical-publication").stream()
                        .filter(entry -> entry.transactionId().equals(KnowledgeCatalog.claimDigest("kr-p-" + key)))
                        .findFirst()
                        .orElseThrow()
                        .sequence()
                : reserved.sequence();
        records.commit(
                KnowledgeCatalog.claimDigest("kr-r-" + key),
                committedRevision,
                RECEIPT,
                key,
                Map.of("inputDigest", inputDigest, "status", result.status(), "itemId", saved.itemId()));
        return result;
    }

    private BestieManagement.Result result(
            final String status, final String id, final BestieRememberAuthority.Selection selection) {
        if ("saved".equals(status) || "already-known".equals(status)) {
            final var live = knowledge.current().get(id);
            if (live == null
                    || live.state() != BestieKnowledgeService.State.ACTIVE
                    || !knowledge.permits(live, selection.destination(), clock.instant())) {
                return new BestieManagement.Result(
                        "denied",
                        "Remember result is no longer usable under current restrictions.",
                        Map.of("itemId", id));
            }
        }
        return new BestieManagement.Result(
                status, "Explicit remember result; no model or inferred learning was invoked.", Map.of("itemId", id));
    }

    private String text(final Map<String, Object> input, final String key, final int maximum) {
        final var value = input.get(key);
        require(
                value instanceof String string && !string.isBlank() && string.length() <= maximum,
                "Bounded literal text required");
        return (String) value;
    }

    private BestieManagement.Row row(
            final BestieKnowledgeService.Document document, final long revision, final boolean detail) {
        final var fields = new LinkedHashMap<String, Object>();
        fields.put("kind", document.kind().name().toLowerCase(Locale.ROOT));
        fields.put("scope", document.scope());
        fields.put("applicability", document.applicability());
        fields.put("state", document.state().name().toLowerCase(Locale.ROOT).replace('_', '-'));
        fields.put("qualification", document.qualification().name().toLowerCase(Locale.ROOT));
        fields.put("humanProtected", document.humanProtected());
        fields.put("evidenceCount", document.evidence().size());
        fields.put("dependencyCount", document.dependencies().size());
        fields.put("retainUntil", document.policy().retainUntil().toString());
        fields.put("expired", !clock.instant().isBefore(document.policy().retainUntil()));
        if (document.reason() != null) {
            fields.put("reason", document.reason());
        }
        if (detail
                && document.state() != BestieKnowledgeService.State.FORGOTTEN
                && authority.safeText(document.body())) {
            fields.put("body", document.body());
        }
        return new BestieManagement.Row(
                document.id(),
                Long.toString(revision),
                document.kind().name().toLowerCase(Locale.ROOT) + " " + document.id(),
                fields,
                management != null && document.state() != BestieKnowledgeService.State.FORGOTTEN
                        ? document.state() == BestieKnowledgeService.State.PROPOSED
                                        && clock.instant()
                                                .isBefore(document.policy().retainUntil())
                                ? List.of(
                                        BestieManagement.Action.ACCEPT,
                                        BestieManagement.Action.REJECT,
                                        BestieManagement.Action.FORGET)
                                : List.of(BestieManagement.Action.FORGET)
                        : List.of());
    }
}
