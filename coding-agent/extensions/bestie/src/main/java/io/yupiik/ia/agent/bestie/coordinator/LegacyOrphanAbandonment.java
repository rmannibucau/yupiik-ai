/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.Run;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.TerminalTransition;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorRecords.SeparatedCommit;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Entry;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Inspection;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.Snapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Local owner operation, separate from normal worker evidence and normal run recovery. */
public final class LegacyOrphanAbandonment {
    public static final String ACCEPTANCE = "abandon-irreversibly-accept-unknown-effects-no-replay";
    public static final String HOST_ATTESTATION = "same-original-physical-host-no-clones-restores-or-migration";
    private static final String REASON = "legacy-orphan-administratively-abandoned";
    private static final String TRANSACTION_PREFIX = "legacy-orphan-abandon-v1-";
    private static final String WITNESS_KIND = "legacy-orphan-boot-witness";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern PROOF =
            Pattern.compile("linux-host-reboot/([a-f0-9]{32})/([a-f0-9]{32})/([a-f0-9]{32})");
    private static final String CLEANUP_ATTESTATION =
            "owner-independently-verified-worker-custom-tools-descendants-and-resources-cleaned";
    private static final Pattern CLEANUP_PROOF = Pattern.compile(
            "linux-owned-unit/([a-f0-9]{32})/([a-f0-9]{32})/[0-9]+/[0-9]+/[0-9]+/[0-9]+/[a-f0-9]{32}/[a-f0-9]{64}/([a-f0-9]{64}|no-spawn-record)");
    private final BestieJournal journal;
    private final ServiceAdmissionGate gate;
    private final JsonMapper mapper;
    private final Clock clock;
    private final ResourceVerifier resources;

    /** The verifier is part of trusted host composition, never supplied by a CLI option or remote API. */
    public LegacyOrphanAbandonment(
            final BestieJournal journal,
            final ServiceAdmissionGate gate,
            final JsonMapper mapper,
            final Clock clock,
            final ResourceVerifier resources) {
        this.journal = Objects.requireNonNull(journal);
        this.gate = Objects.requireNonNull(gate);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        this.resources = Objects.requireNonNull(resources);
    }

    public Result execute(final Selection selection, final Approval approval) throws IOException {
        return execute(selection, approval, false);
    }

    /** Discover exact candidates without consulting the host or writing any state. */
    public Discovery discover() throws IOException {
        ServiceAdmissionGate.privatePath(gate.home(), true);
        try (final var exclusion = gate.tryExclusiveExisting()) {
            exclusion.verify();
            return inspect(inspection -> {
                final var snapshot = inspection.snapshot();
                final var fence = gate.state(inspection);
                final var loaded = new CoordinatorRecords(journal, mapper).read(snapshot, inspection::readBlob);
                final var handoffs = gate.unmatchedWorkerHandoffs(inspection);
                final var selections = loaded.state().runs().values().stream()
                        .filter(run -> run.status() == RunStatus.RECONCILIATION_REQUIRED
                                && run.claimsHeld()
                                && run.generation() > 0)
                        .flatMap(run -> handoffs.stream()
                                .filter(entry -> entry.entityId().equals(run.attempt()))
                                .map(entry -> new Selection(
                                        fence.generation(),
                                        run.id(),
                                        run.generation(),
                                        run.attempt(),
                                        entry.sequence())))
                        .toList();
                return new Discovery(fence, snapshot.revision(), selections);
            });
        } catch (final UncheckedIOException ioe) {
            throw ioe.getCause();
        }
    }

    /** Explicit preliminary operation; records evidence but never releases the run or changes the fence. */
    public Result witness(final Selection selection) throws IOException {
        return execute(selection, null, true);
    }

    private Result execute(final Selection selection, final Approval approval, final boolean witnessing)
            throws IOException {
        // Unix private-file authority authenticates the local owner. No caller-supplied owner ID.
        final var uid = ownerUid();
        if (approval != null && !ACCEPTANCE.equals(approval.acceptance())) {
            throw refused("Explicit acceptance of irreversible abandonment and unknown effects required");
        }
        if (approval != null && !HOST_ATTESTATION.equals(approval.hostAttestation())) {
            throw refused(
                    "Explicit attestation of the same original physical host, without clones, restores or migration, required");
        }
        try (final var exclusion = gate.tryExclusiveExisting()) {
            exclusion.verify();
            final var checked = inspect(inspection -> check(inspection, selection, uid, approval));
            if (checked.prior() != null) {
                return new Result(
                        "already-abandoned",
                        checked.fence(),
                        checked.revision(),
                        checked.prior().handoffDigest(),
                        checked.prior().externalEffects(),
                        checked.prior().evidence(),
                        checked.entry().sequence());
            }
            // No host calls while holding the journal writer lock. The global gate stays held,
            // and the actual append below checks the exact observed journal revision again.
            final var target = new ResourceTarget(
                    gate.home(),
                    uid,
                    selection,
                    checked.run(),
                    checked.fence(),
                    checked.revision(),
                    checked.entry().digests().getFirst());
            final var boot = resources.observe(target);
            exclusion.verify();
            inspect(inspection -> {
                if (inspection.snapshot().revision() != checked.revision()
                        || !gate.state(inspection).equals(checked.fence())) {
                    throw refused("Fence or journal changed during verification; inspect again");
                }
                return null;
            });
            if (checked.witness() == null) {
                if (approval != null) {
                    throw refused("No baseline boot witness; witness this fence then perform an orderly host reboot");
                }
                if (!witnessing) {
                    return new Result(
                            "boot-witness-required",
                            checked.fence(),
                            checked.revision(),
                            target.handoffDigest(),
                            ExternalEffects.UNKNOWN,
                            null,
                            null);
                }
                final var witness = new BootWitness(
                        selection,
                        checked.fence().revision(),
                        checked.fence().request(),
                        checked.revision(),
                        target.handoffDigest(),
                        uid,
                        boot);
                final var committed = journal.commit(
                        witnessTransaction(selection, checked.fence().revision()),
                        checked.revision(),
                        WITNESS_KIND,
                        selection.attempt(),
                        mapper.toBytes(witness));
                return new Result(
                        "boot-witnessed",
                        checked.fence(),
                        committed.sequence(),
                        target.handoffDigest(),
                        ExternalEffects.UNKNOWN,
                        null,
                        null);
            }
            final var baseline = checked.witness().boot();
            if (!baseline.machineId().equals(boot.machineId())) {
                throw refused("Boot witness belongs to a different host");
            }
            if (baseline.bootId().equals(boot.bootId())) {
                if (approval != null) {
                    throw refused("Same Linux boot: worker descendants may still be alive");
                }
                return new Result(
                        "host-reboot-required",
                        checked.fence(),
                        checked.revision(),
                        target.handoffDigest(),
                        ExternalEffects.UNKNOWN,
                        null,
                        null);
            }
            final var evidence =
                    "linux-host-reboot/" + boot.machineId() + "/" + baseline.bootId() + "/" + boot.bootId();
            if (approval == null) {
                return new Result(
                        "eligible",
                        checked.fence(),
                        checked.revision(),
                        target.handoffDigest(),
                        ExternalEffects.UNKNOWN,
                        evidence,
                        null);
            }
            final var audit = new Disposition(
                    selection,
                    checked.fence().revision(),
                    checked.fence().request(),
                    checked.revision(),
                    target.handoffDigest(),
                    checked.run().boot(),
                    uid,
                    clock.instant().toString(),
                    ACCEPTANCE,
                    HOST_ATTESTATION,
                    ExternalEffects.UNKNOWN,
                    evidence);
            exclusion.verify();
            return commit(checked, audit);
        } catch (final UncheckedIOException ioe) {
            throw ioe.getCause();
        }
    }

    /** Called under current controller runtime and admission exclusion, never by a remote caller. */
    Map<String, Object> operatorCleanup(
            final ServiceAdmissionGate.State expected,
            final String run,
            final long generation,
            final String token,
            final CleanupVerifier verifier)
            throws IOException {
        final var uid = ownerUid();
        try (final var exclusion = gate.tryExclusiveExisting()) {
            exclusion.verify();
            final var checked = inspect(inspection -> {
                if (!expected.equals(gate.state(inspection))) {
                    throw refused("Current controller fence changed");
                }
                final var snapshot = inspection.snapshot();
                final var target = new CoordinatorRecords(journal, mapper)
                        .read(snapshot, inspection::readBlob)
                        .state()
                        .runs()
                        .get(run);
                if (target == null || target.generation() != generation || target.attempt() == null) {
                    throw refused("Exact run generation unavailable");
                }
                final var handoffs = snapshot.entries().stream()
                        .filter(entry -> entry.kind().equals("service-worker")
                                && entry.entityId().equals(target.attempt()))
                        .toList();
                if (handoffs.size() != 1) {
                    throw refused("Exact original worker handoff required");
                }
                final var handoff = handoffs.getFirst();
                final var selection =
                        new Selection(expected.generation(), run, generation, target.attempt(), handoff.sequence());
                final var exact = check(inspection, selection, uid, null);
                if (exact.prior() != null) {
                    final var prior = exact.prior();
                    if (!hasDispositionStatus(target)
                            || !expected.fenced()
                            || expected.closed()
                            || expected.revision() != prior.fenceRevision()
                            || !expected.request().equals(prior.fenceRequest())
                            || !OwnerOrphanRecovery.ACCEPTANCE.equals(prior.acceptance())) {
                        throw refused("Current fence or exact disposition changed");
                    }
                    return new CleanupCheck(selection, exact, null);
                }
                if (target.leaseUntil() != null && clock.instant().isBefore(Instant.parse(target.leaseUntil()))) {
                    throw refused("Worker control lease remains current");
                }
                return new CleanupCheck(
                        selection, exact, gate.exactWorkerProcess(inspection, handoff, target.id(), target.boot()));
            });
            final var exact = checked.exact();
            if (exact.prior() != null) {
                if (token != null && token.equals(cleanupToken(exact.prior()))) {
                    return Map.of("status", "abandoned", "reason", "Exact owner disposition already recorded");
                }
                throw refused("Run already has an administrative disposition");
            }
            final var target = new ResourceTarget(
                    gate.home(),
                    uid,
                    checked.selection(),
                    exact.run(),
                    exact.fence(),
                    exact.revision(),
                    exact.entry().digests().getFirst());
            final var evidence = verifier.observe(target, checked.process());
            final var proof = CLEANUP_PROOF.matcher(evidence);
            if (!proof.matches()
                    || !proof.group(3)
                            .equals(
                                    checked.process() == null
                                            ? "no-spawn-record"
                                            : checked.process().digest())
                    || (exact.witness() != null
                            && !exact.witness().boot().equals(new HostBoot(proof.group(1), proof.group(2))))) {
                throw refused("Native cleanup observation conflicts with exact handoff or boot witness");
            }
            exclusion.verify();
            inspect(inspection -> {
                if (inspection.snapshot().revision() != exact.revision()
                        || !gate.state(inspection).equals(expected)) {
                    throw refused("Fence or journal changed during verification; inspect again");
                }
                LegacyOrphanObligations.verify(gate.home(), mapper, inspection, exact.run());
                return null;
            });
            final var audit = new Disposition(
                    checked.selection(),
                    expected.revision(),
                    expected.request(),
                    exact.revision(),
                    target.handoffDigest(),
                    exact.run().boot(),
                    uid,
                    clock.instant().toString(),
                    OwnerOrphanRecovery.ACCEPTANCE,
                    CLEANUP_ATTESTATION,
                    ExternalEffects.UNKNOWN,
                    evidence);
            final var current = cleanupToken(audit);
            if (token == null) {
                return Map.of(
                        "status",
                        "eligible",
                        "reason",
                        exact.witness() == null
                                ? "Exact orphan and current owned unit corroborated; no historical boot witness. Independently verify the original physical host, home and cleanup"
                                : "Exact orphan and current owned unit corroborated; earlier host/boot witness matches. Independently verify cleanup on the original physical host and home",
                        "token",
                        current);
            }
            if (!token.equals(current)) {
                throw refused("Exact recovery token is stale; check again");
            }
            exclusion.verify();
            commit(exact, audit);
            return Map.of(
                    "status",
                    "abandoned",
                    "reason",
                    "Administrative disposition recorded; effects UNKNOWN and no replay");
        } catch (final UncheckedIOException ioe) {
            throw ioe.getCause();
        }
    }

    private int ownerUid() throws IOException {
        ServiceAdmissionGate.privatePath(gate.home(), true);
        final var owner = Files.getAttribute(gate.home(), "unix:uid", LinkOption.NOFOLLOW_LINKS);
        if (!(owner instanceof Integer uid) || uid < 0) {
            throw refused("Local owner UID unavailable");
        }
        return uid;
    }

    private String cleanupToken(final Disposition audit) {
        return BestieCoordinator.hash(String.join(
                "\n",
                "owner-orphan-v1",
                gate.home().toString(),
                audit.selection().toString(),
                Long.toString(audit.fenceRevision()),
                audit.fenceRequest(),
                Long.toString(audit.journalRevision()),
                audit.handoffDigest(),
                audit.controllerBoot(),
                Integer.toString(audit.ownerUid()),
                audit.acceptance(),
                audit.evidence()));
    }

    private Result commit(final Checked checked, final Disposition audit) {
        final var selection = audit.selection();
        final var prior = checked.envelope();
        final var runs = new HashMap<>(prior.runs());
        final var run = runs.get(selection.run());
        runs.put(
                run.id(),
                new Run(
                        run.id(),
                        run.spec(),
                        run.source(),
                        run.intent(),
                        RunStatus.FAILED,
                        run.generation(),
                        run.invocation(),
                        false,
                        run.cancelRequested(),
                        run.attempt(),
                        run.boot(),
                        run.pid(),
                        run.processStart(),
                        run.leaseUntil(),
                        run.invocationDeadline(),
                        null,
                        null,
                        run.checkpoints(),
                        REASON));
        final var terminals = new HashMap<>(prior.terminals());
        terminals.put(run.id(), new TerminalTransition(run.generation(), audit.at()));
        final var bytes = mapper.toBytes(new SeparatedCommit(
                runs,
                prior.schedules(),
                prior.receipts(),
                terminals,
                prior.contents(),
                prior.isolatedRuns(),
                prior.contentVersion(),
                audit));
        final var committed = journal.commit(
                transaction(selection.handoffSequence()), checked.revision(), "coordinator", "runtime", bytes);
        return new Result(
                "abandoned",
                checked.fence(),
                committed.sequence(),
                audit.handoffDigest(),
                ExternalEffects.UNKNOWN,
                audit.evidence(),
                committed.sequence());
    }

    private Checked check(
            final Inspection inspection, final Selection selection, final int uid, final Approval approval)
            throws IOException {
        final var snapshot = inspection.snapshot();
        final var fence = gate.state(inspection);
        final var handoff = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker")
                        && entry.entityId().equals(selection.attempt()))
                .toList();
        if (handoff.size() != 1
                || handoff.getFirst().operation() != BestieJournal.Operation.PUT
                || handoff.getFirst().sequence() != selection.handoffSequence()
                || handoff.getFirst().digests().size() != 1
                || !new String(inspection.readBlob(handoff.getFirst().digests().getFirst()), StandardCharsets.US_ASCII)
                        .equals(selection.attempt() + "\n" + selection.runGeneration())) {
            throw refused("Exact original worker handoff required");
        }
        final var entry = handoff.getFirst();
        final var previous = dispositionFrame(snapshot, entry);
        if (previous != null) {
            final var disposition = checkedDisposition(mapper, snapshot, inspection::readBlob, entry, previous);
            if (disposition == null
                    || !selection.equals(disposition.selection())
                    || uid != disposition.ownerUid()
                    || (approval != null
                            && (approval.fenceRevision() != disposition.fenceRevision()
                                    || approval.journalRevision() != disposition.journalRevision()
                                    || !Objects.equals(approval.handoffDigest(), disposition.handoffDigest())))) {
                throw refused("Existing disposition is inconsistent with this exact selection or owner");
            }
            return new Checked(fence, snapshot.revision(), previous, null, null, disposition, null);
        }
        if (!fence.fenced()
                || fence.closed()
                || fence.request().isEmpty()
                || !fence.generation().equals(selection.serviceGeneration())
                || entry.sequence() >= fence.revision()) {
            throw refused("Exact fenced, unclosed service generation required");
        }
        if (approval != null
                && (approval.fenceRevision() != fence.revision()
                        || approval.journalRevision() != snapshot.revision()
                        || !entry.digests().getFirst().equals(approval.handoffDigest()))) {
            throw refused("Fence, journal revision or handoff changed; inspect again");
        }
        if (!gate.foregroundClosed(inspection)) {
            throw refused("Unresolved foreground resources");
        }
        // A fence reopened and re-established under a reused controller ID cannot validate a witness.
        final var witnessEntry = snapshot.entries().stream()
                .filter(candidate -> candidate.transactionId().equals(witnessTransaction(selection, fence.revision())))
                .findFirst()
                .orElse(null);
        final BootWitness witness;
        if (witnessEntry == null) {
            witness = null;
        } else {
            if (witnessEntry.operation() != BestieJournal.Operation.PUT
                    || !WITNESS_KIND.equals(witnessEntry.kind())
                    || !selection.attempt().equals(witnessEntry.entityId())
                    || witnessEntry.digests().size() != 1) {
                throw refused("Invalid boot witness frame");
            }
            witness = mapper.fromBytes(
                    BootWitness.class,
                    inspection.readBlob(witnessEntry.digests().getFirst()));
            if (!selection.equals(witness.selection())
                    || fence.revision() != witness.fenceRevision()
                    || !fence.request().equals(witness.fenceRequest())
                    || witness.ownerUid() != uid
                    || witness.boot() == null
                    || witnessEntry.sequence() != witness.journalRevision() + 1
                    || witness.journalRevision() < fence.revision()
                    || !entry.digests().getFirst().equals(witness.handoffDigest())) {
                throw refused("Boot witness does not bind this unchanged fence and handoff");
            }
        }
        if (!gate.unmatchedWorkerHandoffs(inspection).equals(List.of(entry))
                || snapshot.entries().stream()
                        .anyMatch(candidate -> candidate.entityId().equals(selection.attempt())
                                && (candidate.kind().equals("service-worker-proof")
                                        || candidate.kind().equals("service-worker-closure")))) {
            throw refused("Target is not the sole unmatched handoff without any proof or closure record");
        }
        final var latest = snapshot.entries().reversed().stream()
                .filter(candidate -> candidate.operation() == BestieJournal.Operation.PUT
                        && candidate.kind().equals("coordinator"))
                .findFirst()
                .orElseThrow(() -> refused("Coordinator state unavailable"));
        final var envelope = mapper.fromBytes(
                SeparatedCommit.class, inspection.readBlob(latest.digests().getFirst()));
        final var loaded = new CoordinatorRecords(journal, mapper).read(snapshot, inspection::readBlob);
        final var run = loaded.state().runs().get(selection.run());
        if (!Integer.valueOf(2).equals(envelope.contentVersion())
                || run == null
                || run.spec() == null
                || !selection.run().equals(run.id())
                || run.status() != RunStatus.RECONCILIATION_REQUIRED
                || !run.claimsHeld()
                || run.outcome() != null
                || run.generation() != selection.runGeneration()
                || !selection.attempt().equals(run.attempt())
                || run.boot() == null
                || !ID.matcher(run.boot()).matches()
                || envelope.terminals().containsKey(run.id())
                || !("service-drain-termination-unconfirmed".equals(run.reason())
                        || "owner-restarted".equals(run.reason())
                        || "effects-unconfirmed".equals(run.reason()))) {
            throw refused("Exact held legacy orphan without an outcome required");
        }
        if (loaded.state().runs().values().stream()
                .anyMatch(other -> !other.id().equals(run.id())
                        && (!other.status().terminal()
                                || other.claimsHeld()
                                || selection.attempt().equals(other.attempt())))) {
            throw refused("Other coordinator run obligations remain");
        }
        LegacyOrphanObligations.verify(gate.home(), mapper, inspection, run);
        return new Checked(fence, snapshot.revision(), entry, run, envelope, null, witness);
    }

    /** Used by service drainage and orphan eligibility, not worker evidence, outcome acceptance, or replay. */
    public static boolean resolves(
            final JsonMapper mapper,
            final Snapshot snapshot,
            final Function<String, byte[]> reader,
            final Entry handoff) {
        final var frame = dispositionFrame(snapshot, handoff);
        return frame != null && checkedDisposition(mapper, snapshot, reader, handoff, frame) != null;
    }

    static boolean resolvesForDrain(final JsonMapper mapper, final Inspection inspection, final Run run) {
        if (!hasDispositionStatus(run)) {
            return false;
        }
        final var snapshot = inspection.snapshot();
        final var handoffs = snapshot.entries().stream()
                .filter(entry -> entry.kind().equals("service-worker")
                        && entry.entityId().equals(run.attempt()))
                .toList();
        if (handoffs.size() != 1) {
            return false;
        }
        final var handoff = handoffs.getFirst();
        final var frame = dispositionFrame(snapshot, handoff);
        final var audit =
                frame == null ? null : checkedDisposition(mapper, snapshot, inspection::readBlob, handoff, frame);
        return audit != null
                && audit.selection().run().equals(run.id())
                && audit.selection().runGeneration() == run.generation()
                && Objects.equals(audit.controllerBoot(), run.boot());
    }

    static boolean hasDispositionStatus(final Run run) {
        return run.status() == RunStatus.FAILED
                && !run.claimsHeld()
                && run.outcome() == null
                && REASON.equals(run.reason());
    }

    private static Entry dispositionFrame(final Snapshot snapshot, final Entry handoff) {
        return snapshot.entries().stream()
                .filter(entry -> entry.transactionId().equals(transaction(handoff.sequence())))
                .findFirst()
                .orElse(null);
    }

    private static Disposition checkedDisposition(
            final JsonMapper mapper,
            final Snapshot snapshot,
            final Function<String, byte[]> reader,
            final Entry handoff,
            final Entry frame) {
        if (frame.operation() != BestieJournal.Operation.PUT
                || !frame.kind().equals("coordinator")
                || !frame.entityId().equals("runtime")
                || frame.digests().size() != 1
                || handoff.operation() != BestieJournal.Operation.PUT
                || !handoff.kind().equals("service-worker")
                || handoff.digests().size() != 1
                || snapshot.exclusions().contains(frame.digests().getFirst())
                || snapshot.exclusions().contains(handoff.digests().getFirst())) {
            return null;
        }
        final var envelope = mapper.fromBytes(
                SeparatedCommit.class, reader.apply(frame.digests().getFirst()));
        final var audit = envelope.legacyOrphanDisposition();
        if (audit == null
                || audit.selection() == null
                || audit.externalEffects() != ExternalEffects.UNKNOWN
                || audit.ownerUid() < 0
                || !handoff.entityId().equals(audit.selection().attempt())
                || handoff.sequence() != audit.selection().handoffSequence()
                || !handoff.digests().getFirst().equals(audit.handoffDigest())
                || audit.fenceRevision() <= handoff.sequence()
                || audit.journalRevision() < audit.fenceRevision()
                || frame.sequence() != audit.journalRevision() + 1
                || audit.evidence() == null) {
            return null;
        }
        final var selected = audit.selection();
        if (!new String(reader.apply(handoff.digests().getFirst()), StandardCharsets.US_ASCII)
                .equals(selected.attempt() + "\n" + selected.runGeneration())) {
            return null;
        }
        if (OwnerOrphanRecovery.ACCEPTANCE.equals(audit.acceptance())) {
            final var proof = CLEANUP_PROOF.matcher(audit.evidence());
            if (!CLEANUP_ATTESTATION.equals(audit.hostAttestation())
                    || !proof.matches()
                    || snapshot.entries().stream()
                            .anyMatch(entry -> entry.entityId().equals(selected.attempt())
                                    && (entry.kind().equals("service-worker-proof")
                                            || entry.kind().equals("service-worker-closure")))) {
                return null;
            }
            final var processes = snapshot.entries().stream()
                    .filter(entry -> entry.entityId().equals(selected.attempt())
                            && entry.kind().equals("service-worker-process"))
                    .toList();
            if (processes.isEmpty()
                    ? !"no-spawn-record".equals(proof.group(3))
                    : processes.size() != 1
                            || processes.getFirst().sequence() <= handoff.sequence()
                            || processes.getFirst().sequence() > audit.journalRevision()
                            || processes.getFirst().operation() != BestieJournal.Operation.PUT
                            || !processes.getFirst().digests().equals(List.of(proof.group(3)))
                            || snapshot.exclusions().contains(proof.group(3))) {
                return null;
            }
        } else if (!ACCEPTANCE.equals(audit.acceptance())
                || !HOST_ATTESTATION.equals(audit.hostAttestation())
                || !validBootAudit(mapper, snapshot, reader, audit)) {
            return null;
        }
        final var fence = snapshot.entries().stream()
                .filter(entry -> entry.sequence() == audit.fenceRevision())
                .findFirst()
                .orElse(null);
        if (fence == null
                || fence.operation() != BestieJournal.Operation.PUT
                || !fence.kind().equals("service-control")
                || !fence.entityId().equals("home")
                || fence.digests().size() != 1
                || snapshot.exclusions().contains(fence.digests().getFirst())
                || audit.fenceRequest() == null
                || !ID.matcher(audit.fenceRequest()).matches()
                || !new String(reader.apply(fence.digests().getFirst()), StandardCharsets.US_ASCII)
                        .equals(selected.serviceGeneration() + "\ntrue\n" + audit.fenceRequest() + "\nfalse")) {
            return null;
        }
        final var run = envelope.runs().get(selected.run());
        final var terminal = envelope.terminals().get(selected.run());
        return run != null
                        && selected.run().equals(run.id())
                        && selected.attempt().equals(run.attempt())
                        && selected.runGeneration() == run.generation()
                        && Objects.equals(run.boot(), audit.controllerBoot())
                        && hasDispositionStatus(run)
                        && terminal != null
                        && terminal.generation() == run.generation()
                        && Objects.equals(terminal.terminalAt(), audit.at())
                ? audit
                : null;
    }

    private static boolean validBootAudit(
            final JsonMapper mapper,
            final Snapshot snapshot,
            final Function<String, byte[]> reader,
            final Disposition audit) {
        final var proof = PROOF.matcher(audit.evidence());
        if (!proof.matches() || proof.group(2).equals(proof.group(3))) {
            return false;
        }
        final var selected = audit.selection();
        final var witnessFrame = snapshot.entries().stream()
                .filter(entry ->
                        witnessTransaction(selected, audit.fenceRevision()).equals(entry.transactionId()))
                .findFirst()
                .orElse(null);
        if (witnessFrame == null
                || witnessFrame.operation() != BestieJournal.Operation.PUT
                || !WITNESS_KIND.equals(witnessFrame.kind())
                || !selected.attempt().equals(witnessFrame.entityId())
                || witnessFrame.digests().size() != 1
                || snapshot.exclusions().contains(witnessFrame.digests().getFirst())
                || witnessFrame.sequence() > audit.journalRevision()) {
            return false;
        }
        final var witness = mapper.fromBytes(
                BootWitness.class, reader.apply(witnessFrame.digests().getFirst()));
        return selected.equals(witness.selection())
                && witness.ownerUid() == audit.ownerUid()
                && witness.fenceRevision() == audit.fenceRevision()
                && Objects.equals(witness.fenceRequest(), audit.fenceRequest())
                && Objects.equals(witness.handoffDigest(), audit.handoffDigest())
                && witness.journalRevision() >= audit.fenceRevision()
                && witnessFrame.sequence() == witness.journalRevision() + 1
                && Objects.equals(witness.boot(), new HostBoot(proof.group(1), proof.group(2)))
                && !proof.group(3).equals("0".repeat(32));
    }

    private static String transaction(final long sequence) {
        return TRANSACTION_PREFIX + sequence;
    }

    private static String witnessTransaction(final Selection selection, final long fenceRevision) {
        return "legacy-orphan-boot-v1-" + selection.handoffSequence() + "-" + fenceRevision;
    }

    private <T> T inspect(final Observation<T> observation) throws IOException {
        return journal.inspect(inspection -> {
            try {
                return observation.read(inspection);
            } catch (final IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    private static IOException refused(final String message) {
        return new IOException(message);
    }

    @FunctionalInterface
    private interface Observation<T> {
        T read(Inspection inspection) throws IOException;
    }

    @FunctionalInterface
    public interface ResourceVerifier {
        HostBoot observe(ResourceTarget target) throws IOException;
    }

    @FunctionalInterface
    interface CleanupVerifier {
        String observe(ResourceTarget target, ServiceAdmissionGate.WorkerProcess process) throws IOException;
    }

    @JsonModel
    public record HostBoot(String machineId, String bootId) {
        public HostBoot {
            if (machineId == null
                    || bootId == null
                    || !machineId.matches("[a-f0-9]{32}")
                    || !bootId.matches("[a-f0-9]{32}")
                    || machineId.equals("0".repeat(32))
                    || bootId.equals("0".repeat(32))) {
                throw new IllegalArgumentException("Invalid native machine or boot identity");
            }
        }
    }

    @JsonModel
    public record BootWitness(
            Selection selection,
            long fenceRevision,
            String fenceRequest,
            long journalRevision,
            String handoffDigest,
            int ownerUid,
            HostBoot boot) {}

    public record ResourceTarget(
            Path home,
            int ownerUid,
            Selection selection,
            Run run,
            ServiceAdmissionGate.State fence,
            long journalRevision,
            String handoffDigest) {}

    @JsonModel
    public record Selection(
            String serviceGeneration, String run, long runGeneration, String attempt, long handoffSequence) {
        public Selection {
            if (serviceGeneration == null
                    || !ID.matcher(serviceGeneration).matches()
                    || run == null
                    || !DIGEST.matcher(run).matches()
                    || runGeneration <= 0
                    || attempt == null
                    || !ID.matcher(attempt).matches()
                    || handoffSequence <= 0) {
                throw new IllegalArgumentException("Exact service generation, run, attempt and handoff required");
            }
        }
    }

    public record Approval(
            long fenceRevision,
            long journalRevision,
            String handoffDigest,
            String acceptance,
            String hostAttestation) {}

    @JsonModel
    public enum ExternalEffects {
        UNKNOWN
    }

    public record Result(
            String status,
            ServiceAdmissionGate.State fence,
            long journalRevision,
            String handoffDigest,
            ExternalEffects externalEffects,
            String evidence,
            Long dispositionSequence) {}

    public record Discovery(ServiceAdmissionGate.State fence, long journalRevision, List<Selection> candidates) {}

    @JsonModel
    public record Disposition(
            Selection selection,
            long fenceRevision,
            String fenceRequest,
            long journalRevision,
            String handoffDigest,
            String controllerBoot,
            int ownerUid,
            String at,
            String acceptance,
            String hostAttestation,
            ExternalEffects externalEffects,
            String evidence) {}

    private record Checked(
            ServiceAdmissionGate.State fence,
            long revision,
            Entry entry,
            Run run,
            SeparatedCommit envelope,
            Disposition prior,
            BootWitness witness) {}

    private record CleanupCheck(Selection selection, Checked exact, ServiceAdmissionGate.WorkerProcess process) {}
}
