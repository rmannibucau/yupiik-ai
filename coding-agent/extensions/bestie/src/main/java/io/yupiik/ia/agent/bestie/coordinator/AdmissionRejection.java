/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Objects;

/** A known admission denial. Public diagnostics are constants, never interpolated configuration or exception text. */
public final class AdmissionRejection extends IllegalArgumentException {
    private final Reason reason;

    public AdmissionRejection(final Reason reason) {
        super(Objects.requireNonNull(reason).detail());
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    @JsonModel
    public enum Reason {
        SERVICE_ADMISSIONS_FENCED(
                "service-admissions-fenced",
                "Bestie service admissions are fenced. Check service status and ask the service operator to restore"
                        + " admission readiness. Refresh before submitting a new run."),
        CONFIGURATION_CHANGED(
                "configuration-changed", "Reload Bestie configuration and review the task before retrying."),
        AGENT_UNAVAILABLE("agent-unavailable", "Select an agent from the current owner configuration."),
        PROJECT_UNAVAILABLE("project-unavailable", "Select a project from the current owner configuration."),
        EXECUTION_POLICY_UNAVAILABLE("execution-policy-unavailable", "Select an available execution policy."),
        INSTRUCTIONS_UNSUPPORTED("instructions-unsupported", "Remove instruction references from the background task."),
        KNOWLEDGE_OVERRIDES_UNSUPPORTED(
                "knowledge-overrides-unsupported", "Remove custom knowledge scopes and provider exceptions."),
        KNOWLEDGE_DISCLOSURE_DENIED(
                "knowledge-disclosure-denied", "Review the owner knowledge reuse policy for the selected route."),
        KNOWLEDGE_UNAVAILABLE(
                "knowledge-unavailable", "Review the task's required knowledge references and their availability."),
        INVALID_TASK("invalid-task", "Review the task definition and the submitted typed input values."),
        TOOL_CEILING_REQUIRED("tool-ceiling-required", "Set an explicit task tool list, even if it is empty."),
        TOOL_NOT_ALLOWED("tool-not-allowed", "Remove tools outside the selected agent and execution policy ceilings."),
        REPORT_CAPABILITY_REQUIRED(
                "report-capability-required", "Disable task reports or select an authorized report capability."),
        REPORT_OUTPUT_DENIED(
                "report-output-denied", "The owner permissions.deny blocks artifact_output for this task."),
        COMMAND_CAPABILITY_REQUIRED(
                "command-capability-required",
                "Remove command credential requests or select an authorized command capability."),
        UNSAFE_WORKER_ENVIRONMENT(
                "unsafe-worker-environment",
                "Select an execution policy without literal or inherited command environment values."),
        NETWORK_NOT_ALLOWED("network-not-allowed", "Use valid task network rules within the execution policy ceiling."),
        ROUTE_UNAVAILABLE(
                "route-unavailable", "Select an explicit provider and model allowed by the execution policy."),
        REQUEST_LIMITS_UNSUPPORTED(
                "request-limits-unsupported", "Review the task limits against the execution policy's request mode."),
        TASK_SCRATCH_UNAVAILABLE(
                "task-scratch-unavailable",
                "Review Bestie's task root and ensure existing task scratch is a non-symlink mode-0700 directory"
                        + " owned by the Bestie user."),
        WORKSPACE_UNAVAILABLE(
                "workspace-unavailable",
                "Review the configured project and workspace directories and their access permissions."),
        WORKSPACE_NOT_ALLOWED(
                "workspace-not-allowed",
                "Use an allowed workspace within the selected project, or use a task-managed workspace."),
        PRIVATE_PROJECT_REQUIRED(
                "private-project-required", "Use a project private to this task or turn off independent runs."),
        WORKER_NOT_QUALIFIED(
                "worker-not-qualified", "Review worker sandbox and execution policy readiness before retrying.");

        private final String code;
        private final String detail;

        Reason(final String code, final String detail) {
            this.code = code;
            this.detail = detail;
        }

        public String code() {
            return code;
        }

        public String toJsonString() {
            return code;
        }

        public String detail() {
            return detail;
        }
    }
}
