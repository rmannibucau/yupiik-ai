/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Objects;

/**
 * Production shutdown is deliberately unavailable until the coordinator's authoritative gate is wired.
 * No journal status, PID, health result or systemd state constitutes shutdown evidence.
 *
 * <p>Parent integration hook: replace the produced {@link ServiceLifecycle.DrainController} with an
 * owner-authenticated implementation of {@link ServiceLifecycle.DrainController#stopAdmissionsAndDrain(Path)}.
 * It must durably publish shutdown under the SAME cross-process exclusion used at EVERY admission and
 * dispatch (manual, automation, retry, recovery and descendant launch). Those paths must reject a
 * persisted shutdown intent before committing admission or launching work, and retain the gate through
 * the commit/launch ownership handoff. Merely checking a flag before launch leaves a race.
 *
 * <p>The returned lease must keep that fence authoritative across coordinator/service exit; persist
 * cancellation and unresolved ownership; drain workers, descendants AND foreground resources; and
 * revalidate evidence on every currentEvidence call. Lease close must never clear shutdown or release unresolved ownership.
 * Only an explicit normal-owner resume may reopen admission. A separate shutdown marker here, without
 * connecting those runtime gates, would not fence anything and must not return successful evidence.
 */
public final class UnconnectedServiceDrainController implements ServiceLifecycle.DrainController {
    private final Clock clock;

    public UnconnectedServiceDrainController(final Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public ServiceLifecycle.DrainLease stopAdmissionsAndDrain(final Path home) throws IOException {
        throw new IOException("Service shutdown blocked at " + clock.instant()
                + ": authoritative durable admission/dispatch fence is not connected; ownership retained");
    }
}
