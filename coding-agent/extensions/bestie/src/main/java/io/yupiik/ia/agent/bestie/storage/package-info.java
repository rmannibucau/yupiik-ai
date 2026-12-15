/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
/**
 * Model-free storage lifecycle for a single Bestie home.
 *
 * <h2>Publication and privacy purge</h2>
 * The parent controller supplies authorization, opaque identities and the current journal revision.
 * Content producers use {@link io.yupiik.ia.agent.bestie.storage.BestieJournal#commitDependent}
 * for all controlled derivatives, including pending proposals, revisions and snapshots.
 * Independent usage, deduplication, rejection, effect and ownership receipts must not contain user
 * content or depend on the purgeable bytes whose removal they survive.
 *
 * <p>The controller previews the selected roots, fences affected dispatch/publication and invalidates
 * retained runtime capabilities before calling {@code purge} with the preview revision.
 * A stale revision requires a fresh preview, not an unconditional retry against a new revision.
 * Journal purge durably excludes the transitive controlled blob closure before deleting it and
 * acknowledges only after deletion namespace durability. Recovery reapplies exclusions before
 * validating missing references. None of these operations establishes worker termination.
 *
 * <p>Journal completion is deliberately scoped to journal-owned blobs. The parent must also remove
 * selected projections/staging files and invalidate controlled caches/viewers before reporting
 * product-wide content completion. In particular, report owners must serialize projection writers
 * and run ReportService recovery after exclusions; recreating a projection from a cached payload is
 * forbidden. Imported source files, reusable workspace files not explicitly selected, provider logs
 * and independently saved exports are outside this deletion boundary.
 *
 * <h2>Controlled backups and repair</h2>
 * {@code createBackup} owns a bounded leaf copy: at most 20 live backup references, 128 source blobs
 * per backup and 8 MiB encoded bytes. Report content and nested backups are excluded.
 * Purge of a source removes its controlled backup copies through durable lineage.
 * {@code restoreBackup} repairs only missing blobs authorized by the intact current journal;
 * it does not replace journal generations, restore old safety/accounting state, overwrite corrupt
 * files or replay work. Supply a known current revision even when an ordinary snapshot fails due
 * to a missing blob. Lost/corrupt journal authority requires reconciliation, never backup rollback.
 * Observed backup expiry is durably excluded before rejection. Retry creation with the original
 * timestamp, selection, age and transaction identity rather than refreshing its lifetime.
 *
 * <h2>Routine retention consumers</h2>
 * {@code retain} is a physical, revision-checked cleanup operation, not just an eligibility query.
 * Controlled backup timestamps/expiry are consumed directly from their committed payloads.
 * For other blobs the owning domain supplies a trusted RetentionTarget per PUT transaction,
 * including historical versions and aliases. Omitted metadata conservatively protects content.
 * Use committed terminal time for run/inbox history, creation time for pending proposals,
 * publication time for reports and last committed conversational-content time for inactive owned
 * sessions, never file mtime, last access, heartbeat or the cleanup invocation time.
 * Owners must establish session inactivity, unresolved activity and content pins before selection;
 * learning/accounting owners preserve expired-unassessed and assessed-input receipts separately.
 *
 * <p>The parent consumes current immutable retention configuration at each sweep, supplies the
 * original admitted expiry and current pins/safety holds, and schedules bounded batches while UIs
 * are closed. A batch excludes at most 256 blobs including dependent controlled copies.
 * Protected aliases/dependents block routine deletion; explicit privacy purge overrides content
 * holds. Reports require their owning projection cleanup and cannot acquire an implicit evidence
 * hold. Imported sources, active knowledge/setup, reusable workspaces and independent safety
 * receipts are not routine history. Capacity failure blocks admission rather than discarding them.
 * No-op cleanup does not append a receipt; successful retry uses the original manifest and time.
 *
 * <p>These APIs perform no provider calls, activation, scheduling or configuration mutation.
 * Directory synchronization requires a qualified local filesystem; injected failure tests are not
 * physical power-loss qualification.
 */
package io.yupiik.ia.agent.bestie.storage;
