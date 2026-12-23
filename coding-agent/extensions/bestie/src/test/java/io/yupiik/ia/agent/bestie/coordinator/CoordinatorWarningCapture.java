/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Captures synchronous coordinator diagnostics without changing logging for other tests. */
final class CoordinatorWarningCapture extends Handler implements AutoCloseable {
    private final Logger logger = Logger.getLogger(BestieCoordinator.class.getName());
    private final Thread caller = Thread.currentThread();
    private final List<LogRecord> records = new ArrayList<>();

    CoordinatorWarningCapture() {
        logger.addHandler(this);
    }

    String only(final String event) {
        final var matches = records.stream()
                .filter(record -> record.getMessage().startsWith(event + " ")
                        || record.getMessage().startsWith(event + ":"))
                .toList();
        assertEquals(1, matches.size(), event);
        final var record = matches.getFirst();
        assertNull(record.getThrown(), "Coordinator warnings must not attach raw exceptions");
        return record.getMessage();
    }

    @Override
    public void publish(final LogRecord record) {
        if (Thread.currentThread() == caller && Level.WARNING.equals(record.getLevel())) {
            records.add(record);
        }
    }

    @Override
    public void flush() {
        // Nothing buffered outside this test.
    }

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}
