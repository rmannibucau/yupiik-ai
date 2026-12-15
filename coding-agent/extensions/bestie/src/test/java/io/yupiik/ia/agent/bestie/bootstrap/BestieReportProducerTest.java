/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.report.ReportRevocation;
import org.junit.jupiter.api.Test;

class BestieReportProducerTest {
    @Test
    void distinguishesStalePolicyFromDisabledReports() {
        assertDenied(ReportRevocation.Reason.POLICY_REVISION_MISMATCH, "new", true);
        assertDenied(ReportRevocation.Reason.REPORTS_DISABLED, "old", false);
        assertTrue(BestieReportProducer.reportEnabled("old", "old", true));
    }

    private void assertDenied(final ReportRevocation.Reason reason, final String live, final boolean enabled) {
        final var denial =
                assertThrows(ReportRevocation.class, () -> BestieReportProducer.reportEnabled("old", live, enabled));
        assertEquals("revoked", denial.code());
        assertEquals(reason, ReportRevocation.reasonOf(denial));
    }
}
