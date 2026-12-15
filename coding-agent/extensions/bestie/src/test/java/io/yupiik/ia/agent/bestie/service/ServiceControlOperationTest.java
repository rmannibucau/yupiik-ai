/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ServiceControlOperationTest {
    @Test
    void preservesExistingAuthenticatedWireNames() {
        assertEquals("status", ServiceControlChannel.Operation.STATUS.wireValue());
        assertEquals("drain", ServiceControlChannel.Operation.DRAIN.wireValue());
        assertEquals("learn", ServiceControlChannel.Operation.LEARN.wireValue());
        for (final var operation : ServiceControlChannel.Operation.values()) {
            assertEquals(operation, ServiceControlChannel.Operation.fromWire(operation.wireValue()));
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"STATUS", "DRAIN", "LEARN", " status", "drain ", "learn ", "restart", "status:drain"})
    void unknownOrMalformedOperationNeverAcquiresControlAuthority(final String value) {
        assertThrows(IllegalArgumentException.class, () -> ServiceControlChannel.Operation.fromWire(value));
    }
}
