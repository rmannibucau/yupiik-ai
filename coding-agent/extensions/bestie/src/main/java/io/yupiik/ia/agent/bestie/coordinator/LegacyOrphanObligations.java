/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static io.yupiik.ia.agent.bestie.storage.BestieJournal.Operation.PUT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.execution.RunBudgetLedger;
import io.yupiik.ia.agent.bestie.git.BestieGitPolicy;
import io.yupiik.ia.agent.bestie.git.BestieGitReadOnlyReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitResourceReceipt;
import io.yupiik.ia.agent.bestie.git.BestieGitSessionBinding.InvocationIdentity;
import io.yupiik.ia.agent.bestie.runtime.BestieConfigurationFingerprint;
import io.yupiik.ia.agent.bestie.runtime.BestieCustomTools;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Entry;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Inspection;
import java.io.IOException;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-side vetoes only. Never certifies worker termination or grants permission to abandon. */
public final class LegacyOrphanObligations {
    private static final String HTTPS_PENDING = "managed-https-pending-v1";
    private static final String HTTPS_RUN_PENDING = "managed-https-run-pending-v1";
    private static final String HTTPS_OBSERVED = "managed-https-observed-v1";
    private static final String HTTPS_DRAINED = "managed-https-drained-v1";
    private static final String CUSTOM_CONSUMED = "custom-invocation";
    private static final String CUSTOM_LAUNCH = "custom-launch-intent";
    private static final String CUSTOM_ACCEPTED = "custom-effect-acceptance";
    private static final String REPORT_TRACKED = "report-staging-tracked";
    private static final String REPORT_INTENT = "report-staging-intent";
    private static final String REPORT_CLEANUP = "report-staging-cleanup";
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern STAGING_DIRECTORY =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    private final JsonMapper mapper;
    private final Inspection inspection;
    private final Run run;
    private final List<Entry> entries;
    private final Map<String, Entry> transactions = new HashMap<>();

    private LegacyOrphanObligations(final JsonMapper mapper, final Inspection inspection, final Run run) {
        this.mapper = mapper;
        this.inspection = inspection;
        this.run = run;
        entries = inspection.snapshot().entries();
        entries.forEach(entry -> transactions.put(entry.transactionId(), entry));
    }

    /** Caller holds service exclusion, has excluded other writers, and supplied the run from this inspection. */
    public static void verify(final Path home, final JsonMapper mapper, final Inspection inspection, final Run run)
            throws IOException {
        try {
            // Older attempt-scoped keys are opaque. Checking only the current identity is safe
            // for the first invocation, not for a continued run with possibly lost prior identities.
            require(
                    run.generation() == 1 && run.invocation() == 1 && run.attempt() != null,
                    "attempt-history-unverified");
            require(run.outcome() == null, "outcome-present");
            final var check = new LegacyOrphanObligations(mapper, inspection, run);
            require(check.latest("run-privacy-fence", run.id()) == null, "run-privacy-fenced");
            check.accounting();
            check.https();
            final var fingerprint = BestieConfigurationFingerprint.digest(mapper, run.spec());
            check.custom(check.binding("custom-simple-json", fingerprint));
            check.git();
            check.reports(home, check.binding("report-staging-cleanup-v1", fingerprint));
        } catch (final RuntimeException unavailable) {
            throw new IOException("legacy-orphan-evidence-unavailable", unavailable);
        }
    }

    private void accounting() throws IOException {
        final var account = RunBudgetLedger.inspectState(inspection, run.id());
        require(
                account != null
                        && run.id().equals(account.runId())
                        && account.limits().equals(run.spec().budget())
                        && account.invocations() == run.invocation()
                        && account.invocations() <= account.limits().maxInvocations()
                        && account.toolCalls() >= 0
                        && account.toolCalls() <= account.limits().maxToolCalls()
                        && account.requests().size() <= account.limits().maxRequests()
                        && account.requests().values().stream()
                                .allMatch(r -> r.settled() && r.inputTokens() >= 0 && r.outputTokens() >= 0),
                "request-accounting-unsettled");
    }

    private void https() throws IOException {
        https(HTTPS_PENDING, digest(HTTPS_PENDING + "\n" + run.id() + "\n" + run.attempt() + "\n" + run.generation()));
        https(HTTPS_RUN_PENDING, digest(HTTPS_RUN_PENDING + "\n" + run.id()));
    }

    private void https(final String kind, final String entity) throws IOException {
        final var blocker = "https-drain-unverified";
        final var pending = single(kind, entity, blocker);
        final var drained = single(HTTPS_DRAINED, entity, blocker);
        final var observed = single(HTTPS_OBSERVED, entity, blocker);
        if (pending == null) {
            require(drained == null && observed == null, blocker);
            return;
        }
        final var exact = bytes(pending);
        require(
                DIGEST.matcher(new String(exact, UTF_8)).matches()
                        && drained != null
                        && drained.transactionId().equals(digest(HTTPS_DRAINED + "\n" + pending.transactionId()))
                        && drained.sequence() > pending.sequence()
                        && Arrays.equals(exact, bytes(drained)),
                blocker);
        // Observation is never closure; if present it must at least belong to the same dispatch.
        require(
                observed == null
                        || (observed.transactionId().equals(digest(HTTPS_OBSERVED + "\n" + pending.transactionId()))
                                && observed.sequence() > pending.sequence()),
                blocker);
    }

    private void custom(final String binding) throws IOException {
        final var blocker = "custom-effect-history-unverified";
        final var selected =
                !BestieCustomTools.selection(run.spec(), mapper).descriptors().isEmpty();
        final var related = new HashSet<String>();
        for (final var consumed : entries) {
            if (!CUSTOM_CONSUMED.equals(consumed.kind())) {
                continue;
            }
            // The oldest format had no attempt grouping. It cannot certify closure for selected custom tools.
            require(!selected || !consumed.entityId().equals(consumed.transactionId()), blocker);
            if (!binding.equals(consumed.entityId())) {
                continue;
            }
            require(
                    selected
                            && consumed.operation() == PUT
                            && DIGEST.matcher(consumed.transactionId()).matches(),
                    blocker);
            final var invocation = consumed.transactionId();
            final var tracked = matches(
                    consumed,
                    CUSTOM_CONSUMED,
                    binding,
                    Map.of("version", 2, "binding", binding, "invocation", invocation, "consumed", true));
            require(
                    tracked
                            || matches(
                                    consumed,
                                    CUSTOM_CONSUMED,
                                    binding,
                                    Map.of(
                                            "version",
                                            1,
                                            "binding",
                                            binding,
                                            "invocation",
                                            invocation,
                                            "consumed",
                                            true)),
                    blocker);
            final var launch = transactions.get(digest(CUSTOM_LAUNCH + "|" + invocation));
            final var accepted = transactions.get(digest(CUSTOM_ACCEPTED + "|" + invocation));
            if (tracked && launch == null && accepted == null) {
                continue; // Only v2 requires durable intent before starting the controller action.
            }
            if (tracked) {
                require(
                        launch != null
                                && launch.sequence() > consumed.sequence()
                                && matches(
                                        launch,
                                        CUSTOM_LAUNCH,
                                        binding,
                                        Map.of(
                                                "version",
                                                1,
                                                "binding",
                                                binding,
                                                "invocation",
                                                invocation,
                                                "launchIntent",
                                                true)),
                        blocker);
                related.add(launch.transactionId());
            } else {
                require(launch == null, blocker);
            }
            if (accepted == null) {
                // A v1 consumption may have dispatched; a v2 launch intent may have run.
                // The required host reboot deals only with local processes. The disposition
                // always audits external effects as UNKNOWN, never as resolved or absent.
                continue;
            }
            require(
                    accepted.sequence() > (tracked ? launch.sequence() : consumed.sequence())
                            && matches(
                                    accepted,
                                    CUSTOM_ACCEPTED,
                                    binding,
                                    Map.of(
                                            "version",
                                            1,
                                            "binding",
                                            binding,
                                            "invocation",
                                            invocation,
                                            "success",
                                            true,
                                            "accepted",
                                            true)),
                    blocker);
            related.add(accepted.transactionId());
        }
        require(
                entries.stream()
                        .noneMatch(entry -> binding.equals(entry.entityId())
                                && Set.of(CUSTOM_LAUNCH, CUSTOM_ACCEPTED).contains(entry.kind())
                                && !related.contains(entry.transactionId())),
                blocker);
    }

    private void git() throws IOException {
        // Drain is home-wide: a terminal sibling run may still have controller resource debt.
        final var latestResources = new HashMap<String, Entry>();
        entries.stream()
                .filter(entry -> BestieGitResourceReceipt.KIND.equals(entry.kind()))
                .forEach(entry -> latestResources.put(entry.entityId(), entry));
        for (final var entry : latestResources.values()) {
            final var resource = mapper.fromBytes(BestieGitResourceReceipt.class, bytes(entry));
            require(
                    resource.drained()
                            && entry.entityId().equals(resource.invocation().attempt()),
                    "git-drain-unverified");
        }
        // A write-capable mediation proof belongs to ordinary Git reconciliation, not this escape hatch.
        final var effects = latest(BestieGitReadOnlyReceipt.KIND, run.attempt());
        final var resources = latest(BestieGitResourceReceipt.KIND, run.attempt());
        final var publication = latest("git-publication-ledger", run.id());
        require(
                publication == null && latest("git-mediated-effects", run.attempt()) == null,
                "git-publication-history-present");
        if (effects == null && resources == null) {
            return; // Git cannot open before publishing attempt-scoped effect and resource records.
        }
        final var expected = new InvocationIdentity(
                run.id(), run.attempt(), run.generation(), run.boot(), run.pid(), run.processStart());
        final var resource =
                resources == null ? null : mapper.fromBytes(BestieGitResourceReceipt.class, bytes(resources));
        require(
                resource != null && expected.equals(resource.invocation()) && resource.drained(),
                "git-drain-unverified");
        final var effect = effects == null ? null : mapper.fromBytes(BestieGitReadOnlyReceipt.class, bytes(effects));
        require(
                effect != null
                        && expected.equals(effect.invocation())
                        && effect.state() == BestieGitReadOnlyReceipt.State.RESOLVED_READ_ONLY
                        && effect.selectionFingerprint().equals(readOnlyGitFingerprint()),
                "git-effects-unsettled");
    }

    private String readOnlyGitFingerprint() throws IOException {
        final var encoded = run.spec().pins().get(BestieGitPolicy.PIN);
        require(encoded != null, "git-effects-unsettled");
        final var grants = mapper.fromString(BestieGitPolicy.Pin.class, encoded).grants().values().stream()
                .map(BestieGitPolicy.Selected::grant)
                .sorted(Comparator.comparing(BestieGitPolicy.Grant::alias))
                .toList();
        require(!grants.isEmpty(), "git-effects-unsettled");
        final var canonical = new StringBuilder("git-actual-grants-v1\n");
        for (final var grant : grants) {
            require(grant.publication() == null, "git-effects-unsettled");
            final var alias = grant.alias();
            final var upstream = URI.create(grant.upstream()).toASCIIString();
            canonical
                    .append(alias.length())
                    .append(':')
                    .append(alias)
                    .append(':')
                    .append(upstream.length())
                    .append(':')
                    .append(upstream)
                    .append(":false\n");
        }
        return digest(canonical.toString());
    }

    private void reports(final Path home, final String binding) throws IOException {
        final var blocker = "report-staging-cleanup-unverified";
        final var tracked = staging(REPORT_TRACKED, binding, false, blocker);
        final var intent = staging(REPORT_INTENT, binding, false, blocker);
        final var cleanup = staging(REPORT_CLEANUP, binding, true, blocker);
        if (intent != null || cleanup != null) {
            require(
                    intent != null
                            && cleanup != null
                            && cleanup.sequence() > intent.sequence()
                            && (tracked == null || intent.sequence() > tracked.sequence()),
                    blocker);
        }
        final var reports = run.spec().task().reports();
        final var legacyUntracked =
                tracked == null && intent == null && reports != null && Boolean.TRUE.equals(reports.enabled());
        verifyEmptyLegacyStaging(home, blocker, legacyUntracked);
    }

    private Entry staging(final String kind, final String binding, final boolean deleted, final String blocker)
            throws IOException {
        final var entry = single(kind, binding, blocker);
        require(Objects.equals(entry, transactions.get(digest(kind + ":" + binding))), blocker);
        if (entry != null) {
            require(
                    matches(
                            entry,
                            kind,
                            binding,
                            deleted
                                    ? Map.of("version", 1, "binding", binding, "deleted", true)
                                    : Map.of("version", 1, "binding", binding)),
                    blocker);
        }
        return entry;
    }

    private static void verifyEmptyLegacyStaging(final Path home, final String blocker, final boolean required)
            throws IOException {
        final var root = home.resolve("report-staging");
        final var store = Files.getFileStore(home);
        final Object rootKey;
        try {
            rootKey = ServiceAdmissionGate.privatePath(root, true).fileKey();
        } catch (final NoSuchFileException missing) {
            require(!required, blocker);
            return;
        }
        require(rootKey != null && store.equals(Files.getFileStore(root)), blocker);
        try (final var stream = Files.newDirectoryStream(root)) {
            require(stream instanceof SecureDirectoryStream<?> && rootKey.equals(directoryKey(stream)), blocker);
            final var directory = (SecureDirectoryStream<Path>) stream;
            int count = 0;
            for (final var child : directory) {
                final var name = child.getFileName();
                require(
                        ++count <= 10_000
                                && STAGING_DIRECTORY.matcher(name.toString()).matches(),
                        blocker);
                final var key = ServiceAdmissionGate.privatePath(child, true).fileKey();
                require(key != null && store.equals(Files.getFileStore(child)), blocker);
                try (final var contents = directory.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                    require(
                            key.equals(directoryKey(contents))
                                    && !contents.iterator().hasNext(),
                            blocker);
                }
                require(key.equals(ServiceAdmissionGate.privatePath(child, true).fileKey()), blocker);
            }
        }
        require(rootKey.equals(ServiceAdmissionGate.privatePath(root, true).fileKey()), blocker);
    }

    private static Object directoryKey(final DirectoryStream<Path> directory) throws IOException {
        return ((SecureDirectoryStream<Path>) directory)
                .getFileAttributeView(BasicFileAttributeView.class)
                .readAttributes()
                .fileKey();
    }

    private Entry latest(final String kind, final String entity) {
        return entries.reversed().stream()
                .filter(e -> kind.equals(e.kind()) && entity.equals(e.entityId()))
                .findFirst()
                .orElse(null);
    }

    private Entry single(final String kind, final String entity, final String blocker) throws IOException {
        final var found = entries.stream()
                .filter(e -> kind.equals(e.kind()) && entity.equals(e.entityId()))
                .limit(2)
                .toList();
        require(found.size() <= 1, blocker);
        require(found.isEmpty() || found.getFirst().operation() == PUT, blocker);
        return found.isEmpty() ? null : found.getFirst();
    }

    private static boolean isRecord(final Entry entry, final String kind, final String entity) {
        return entry.operation() == PUT && kind.equals(entry.kind()) && entity.equals(entry.entityId());
    }

    private boolean matches(final Entry entry, final String kind, final String entity, final Map<String, ?> expected)
            throws IOException {
        return isRecord(entry, kind, entity)
                && Objects.equals(
                        mapper.fromBytes(Object.class, bytes(entry)),
                        mapper.fromBytes(Object.class, mapper.toBytes(expected)));
    }

    private byte[] bytes(final Entry entry) throws IOException {
        require(entry.operation() == PUT && entry.digests().size() == 1, "legacy-orphan-evidence-unavailable");
        return inspection.readBlob(entry.digests().getFirst()); // Excluded/missing latest evidence is a veto.
    }

    private String binding(final String purpose, final String fingerprint) {
        return digest(mapper.toString(
                List.of(purpose, run.id(), run.generation(), run.invocation(), run.attempt(), fingerprint)));
    }

    private static void require(final boolean condition, final String blocker) throws IOException {
        if (!condition) {
            throw new IOException(blocker);
        }
    }

    private static String digest(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
