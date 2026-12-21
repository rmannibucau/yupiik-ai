/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

final class WorkerClosureAssertions {
    private WorkerClosureAssertions() {}

    static void assertDrainRefusedWithFence(final Path home, final ServiceAdmissionGate gate)
            throws InterruptedException {
        final var client = new ServiceControlClient(gate);
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            final var refusal = assertThrows(IOException.class, () -> {
                client.stopAdmissionsAndDrain(home).close();
                fail("Unexpected drain lease with unresolved worker ownership");
            });
            final var state = gate.state();
            assertFalse(state.closed(), "Unresolved worker ownership must not produce a closed fence");
            final var message = refusal.getMessage();
            if (state.fenced() && message != null && message.startsWith("Unconfirmed service drain:")) {
                return;
            }
            // A transient transport or gate failure does not prove that the drain reached its closure check.
            if (System.nanoTime() >= deadline
                    || !("Closed service control peer".equals(message)
                            || "Service control deadline exceeded".equals(message)
                            || "Service gate busy; drain refused".equals(message))) {
                fail("Expected a durable fence and a refusal due to unconfirmed closure", refusal);
            }
            Thread.sleep(25);
        }
    }
}
