/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Shared control-channel timings, independent of executable execution deadlines. */
@JsonModel
public record WorkerControlConfiguration(
        @Property(
                defaultValue = "2000L",
                documentation =
                        "Milliseconds between worker check-ins. Defaults to 2,000 (2 seconds) and must be shorter than `leaseMillis`.")
        Long heartbeatIntervalMillis,

        @Property(
                defaultValue = "10000L",
                documentation =
                        "Milliseconds before the worker's control lease expires without renewal. Defaults to 10,000 (10 seconds).")
        Long leaseMillis,

        @Property(
                defaultValue = "10000L",
                documentation =
                        "Maximum milliseconds for one control request and reply. Defaults to 10,000 (10 seconds). This does not set the "
                                + "tool runtime limit.")
        Long exchangeTimeoutMillis,

        @Property(
                defaultValue = "100L",
                documentation =
                        "Milliseconds between status checks on a custom tool invocation that has already started. Defaults to 100.")
        Long pollIntervalMillis,

        @Property(
                defaultValue = "100L",
                documentation =
                        "Milliseconds between checks that the controller still authorizes a running tool invocation. Defaults to 100.")
        Long authorityCheckIntervalMillis,

        @Property(
                defaultValue = "10000L",
                documentation =
                        "Milliseconds to keep the worker's control channel open after cancellation to receive accounting updates only. "
                                + "Defaults to 10,000 (10 seconds).")
        Long cancellationGraceMillis,

        @Property(
                defaultValue = "5000L",
                documentation =
                        "Milliseconds the controller waits before asking for the worker process to terminate. Defaults to 5,000 (5 "
                                + "seconds).")
        Long processTerminationGraceMillis) {
    public WorkerControlConfiguration {
        heartbeatIntervalMillis = heartbeatIntervalMillis == null ? 2000L : heartbeatIntervalMillis;
        leaseMillis = leaseMillis == null ? 10000L : leaseMillis;
        exchangeTimeoutMillis = exchangeTimeoutMillis == null ? 10000L : exchangeTimeoutMillis;
        pollIntervalMillis = pollIntervalMillis == null ? 100L : pollIntervalMillis;
        authorityCheckIntervalMillis = authorityCheckIntervalMillis == null ? 100L : authorityCheckIntervalMillis;
        cancellationGraceMillis = cancellationGraceMillis == null ? 10000L : cancellationGraceMillis;
        processTerminationGraceMillis = processTerminationGraceMillis == null ? 5000L : processTerminationGraceMillis;
        for (final var value : new long[] {
            heartbeatIntervalMillis,
            leaseMillis,
            exchangeTimeoutMillis,
            pollIntervalMillis,
            authorityCheckIntervalMillis,
            cancellationGraceMillis,
            processTerminationGraceMillis
        }) {
            if (value < 1 || value > 3_600_000) {
                throw new IllegalArgumentException("Worker control intervals must be in 1..3600000 milliseconds");
            }
        }
        if (heartbeatIntervalMillis >= leaseMillis || exchangeTimeoutMillis > leaseMillis) {
            throw new IllegalArgumentException(
                    "Worker heartbeat must be shorter than its lease and exchanges must not exceed it");
        }
    }

    public WorkerControlConfiguration(
            final long heartbeatIntervalMillis,
            final long leaseMillis,
            final long exchangeTimeoutMillis,
            final long pollIntervalMillis,
            final long authorityCheckIntervalMillis,
            final long cancellationGraceMillis) {
        this(
                Long.valueOf(heartbeatIntervalMillis),
                Long.valueOf(leaseMillis),
                Long.valueOf(exchangeTimeoutMillis),
                Long.valueOf(pollIntervalMillis),
                Long.valueOf(authorityCheckIntervalMillis),
                Long.valueOf(cancellationGraceMillis),
                5000L);
    }

    public static WorkerControlConfiguration defaults() {
        return new WorkerControlConfiguration(2000, 10000, 10000, 100, 100, 10000);
    }
}
