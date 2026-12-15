/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;

/** Controller-only labels. Never derive them from exception text or worker data. */
public final class ReportRevocation extends JournalException {
    public enum Reason {
        POLICY_REVISION_MISMATCH,
        REPORTS_DISABLED,
        TASK_REPORTS_DISABLED,
        RUN_UNAVAILABLE,
        RUN_FENCED,
        ATTEMPT_MISMATCH,
        REGISTRATION_UNAVAILABLE,
        ATTEMPT_ALREADY_CLEANED,
        CONTROL_BINDING_MISMATCH,
        DISPATCH_MISMATCH,
        RUN_CHANGED,
        PROCESS_MISMATCH,
        KNOWLEDGE_PIN_UNAVAILABLE,
        CHECKPOINT_UNAVAILABLE,
        INPUT_PURGED,
        OUTPUT_CLOSED,
        PUBLICATION_UNAVAILABLE,
        PUBLICATION_ATTEMPT_MISMATCH,
        UNSPECIFIED
    }

    private final Reason reason;

    public ReportRevocation(final Reason reason) {
        super("revoked", reason.name());
        this.reason = reason;
    }

    public static Reason reasonOf(final RuntimeException failure) {
        return failure instanceof ReportRevocation revoked ? revoked.reason : Reason.UNSPECIFIED;
    }

    public static void require(final boolean allowed, final Reason reason) {
        if (!allowed) {
            throw new ReportRevocation(reason);
        }
    }
}
