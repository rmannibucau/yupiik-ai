/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.git.BestieGitService.Handoff;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Private parent/child protocol. No packet or credential may be included in diagnostics. */
public final class WorkerProtocol {
    public static final int VERSION = 1;
    public static final int MAX_FRAME = 1024 * 1024;

    private WorkerProtocol() {}

    /** Closed control boundaries; wire names are part of the version 1 contract. */
    @JsonModel
    public enum Operation {
        REGISTER("register"),
        HEARTBEAT("heartbeat"),
        REQUEST("request"),
        SETTLE("settle"),
        TOOL("tool"),
        RESOURCES_CLOSED("resources_closed"),
        COMPLETE("complete"),
        REPORT_SUBMIT("report_submit"),
        GIT_OPEN("git_open"),
        GIT_CLOSE("git_close"),
        CUSTOM_INVOKE("custom_invoke"),
        CUSTOM_POLL("custom_poll"),
        MANAGED_HTTPS_INVOKE("managed_https_invoke"),
        MANAGED_HTTPS_POLL("managed_https_poll");

        private final String wireName;

        Operation(final String wireName) {
            this.wireName = wireName;
        }

        public String toJsonString() {
            return wireName;
        }

        public static Operation fromJsonString(final String value) {
            for (final var operation : values()) {
                if (operation.wireName.equals(value)) {
                    return operation;
                }
            }
            throw new IllegalArgumentException("Unsupported worker operation");
        }
    }

    @JsonModel
    public record Launch(
            int version,
            String socket,
            String credential,
            String boot,
            String runId,
            String attempt,
            long generation,
            long revision,
            WorkerControlConfiguration control) {
        public Launch(
                final int version,
                final String socket,
                final String credential,
                final String boot,
                final String runId,
                final String attempt,
                final long generation,
                final long revision) {
            this(version, socket, credential, boot, runId, attempt, generation, revision, null);
        }

        public Launch {
            control = control == null ? WorkerControlConfiguration.defaults() : control;
        }
    }

    @JsonModel
    public record Request(
            int version,
            String credential,
            String boot,
            String runId,
            String attempt,
            long generation,
            long revision,
            long sequence,
            String requestId,
            Operation operation,
            long pid,
            String processStart,
            String operationId,
            long inputTokens,
            long outputTokens,
            Completion completion,
            WorkerReportProtocol.Submission report,
            WorkerCustomToolProtocol.Invocation custom) {
        public Request(
                final int version,
                final String credential,
                final String boot,
                final String runId,
                final String attempt,
                final long generation,
                final long revision,
                final long sequence,
                final String requestId,
                final Operation operation,
                final long pid,
                final String processStart,
                final String operationId,
                final long inputTokens,
                final long outputTokens,
                final Completion completion,
                final WorkerReportProtocol.Submission report) {
            this(
                    version,
                    credential,
                    boot,
                    runId,
                    attempt,
                    generation,
                    revision,
                    sequence,
                    requestId,
                    operation,
                    pid,
                    processStart,
                    operationId,
                    inputTokens,
                    outputTokens,
                    completion,
                    report,
                    null);
        }

        public Request {
            Objects.requireNonNull(operation, "Worker operation is required");
        }
    }

    @JsonModel
    public record Reply(
            int version,
            boolean allowed,
            String code,
            long revision,
            String leaseUntil,
            RunSpec spec,
            Map<String, String> checkpoints,
            ReportResult report,
            Handoff git,
            WorkerCustomToolProtocol.Result custom) {
        public Reply(
                final int version,
                final boolean allowed,
                final String code,
                final long revision,
                final String leaseUntil,
                final RunSpec spec,
                final Map<String, String> checkpoints,
                final ReportResult report,
                final Handoff git) {
            this(version, allowed, code, revision, leaseUntil, spec, checkpoints, report, git, null);
        }
    }

    /** Typed wire result; status names retain the version 1 report contract. */
    @JsonModel
    public record ReportResult(
            WorkerReportProtocol.Status status,
            String failureCode,
            ReportService.Reference report,
            boolean projectionReady) {
        public ReportResult {
            Objects.requireNonNull(status, "Report status is required");
        }

        public static ReportResult of(final WorkerReportProtocol.Reply reply) {
            return new ReportResult(reply.status(), reply.failureCode(), reply.report(), reply.projectionReady());
        }

        public WorkerReportProtocol.Reply result() {
            return new WorkerReportProtocol.Reply(status, failureCode, report, projectionReady);
        }
    }

    @JsonModel
    public record Completion(
            TaskOutcome outcome,
            Map<String, String> checkpoints,
            boolean terminationQualified,
            boolean effectsResolved) {
        public Completion {
            checkpoints = checkpoints == null ? Map.of() : Map.copyOf(checkpoints);
        }
    }

    public static <T> T read(final JsonMapper mapper, final Class<T> type, final DataInputStream input)
            throws IOException {
        final var size = input.readInt();
        if (size <= 0 || size > MAX_FRAME) {
            throw new IOException("Invalid control frame length");
        }
        final var bytes = input.readNBytes(size);
        if (bytes.length != size) {
            throw new IOException("Incomplete control frame");
        }
        return mapper.fromString(type, new String(bytes, StandardCharsets.UTF_8));
    }

    public static void write(final JsonMapper mapper, final Object value, final DataOutputStream output)
            throws IOException {
        final var bytes = mapper.toBytes(value);
        if (bytes.length == 0 || bytes.length > MAX_FRAME) {
            throw new IOException("Control frame capacity exceeded");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
        output.flush();
    }
}
