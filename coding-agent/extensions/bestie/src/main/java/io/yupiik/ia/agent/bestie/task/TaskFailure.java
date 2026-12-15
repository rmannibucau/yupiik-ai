/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package io.yupiik.ia.agent.bestie.task;

import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Runtime-owned classification. No diagnostic text is taken from model output or exceptions. */
@JsonModel
public enum TaskFailure {
    TURN_IO(
            "agent turn",
            "An I/O operation failed before the agent produced a final task outcome. Check provider diagnostics for a more specific transport failure."),
    TURN_INTERRUPTED("agent turn", "The agent turn was interrupted before producing a final task outcome."),
    TURN_BUDGET_DENIED(
            "agent turn",
            "A request or tool reservation was denied. Check the run's budget, deadline, and execution authority."),
    TURN_PROVIDER_PROTOCOL(
            "agent turn",
            "The model provider returned a response that violated the provider protocol. Check the configured model and provider adapter."),
    TURN_INTERNAL(
            "agent turn",
            "An unexpected internal error stopped the agent before completion. The exception text was not retained."),
    TURN_NO_PROGRESS("agent turn", "The agent stopped after repeated tool rounds returned no new information."),
    TURN_EXPLORATION_PLATEAU(
            "agent turn", "The agent stopped after repeatedly exploring information it had already seen."),
    TURN_ITERATION_LIMIT("agent turn", "The agent reached its iteration limit before completing the task."),
    TURN_CANCELLED("agent turn", "The agent turn ended with a cancellation before producing a task outcome."),
    TURN_FAILED_UNKNOWN(
            "agent turn",
            "The agent reported a failure before completion, but its exact cause could not be determined. Check the other retained events for this run."),
    MISSING_OUTPUT("completion validation", "The agent did not return a final task outcome."),
    OUTPUT_TOO_LARGE(
            "completion validation", "The final response exceeded the task's configured UTF-8 result size limit."),
    INVALID_JSON(
            "completion validation",
            "The final response could not be parsed as JSON. Return a JSON object without prose or Markdown fences."),
    EXPECTED_OBJECT("completion validation", "The final JSON value must be an object, not an array or scalar."),
    ENVELOPE_FIELDS(
            "completion validation",
            "A completion envelope must contain exactly the 'outcome' and 'checkpoints' fields."),
    ENVELOPE_OUTCOME("completion validation", "The envelope's 'outcome' field must be a JSON object."),
    OUTCOME_FIELDS(
            "completion validation", "The outcome contains a field that is not part of the task outcome schema."),
    OUTCOME_STATUS(
            "completion validation", "The outcome must have a 'status' of completed, failed, waiting, or blocked."),
    OUTCOME_SCHEMA(
            "completion validation",
            "One or more outcome fields have the wrong JSON type for the task outcome schema."),
    ARTIFACTS(
            "completion validation",
            "The outcome must contain an empty 'artifacts' array. Publish reports through the report tool, not through the completion response."),
    EVIDENCE(
            "completion validation",
            "The outcome must contain an empty 'evidence' array. The model cannot declare trusted evidence in its response."),
    CHECKPOINT_OBJECT("completion validation", "The envelope's 'checkpoints' field must be a JSON object."),
    CHECKPOINT_CAPACITY(
            "completion validation",
            "At most one checkpoint is allowed, including checkpoints supplied by the runtime."),
    CHECKPOINT_VALUE("completion validation", "Each checkpoint must have a string identifier and string content."),
    CHECKPOINT_DUPLICATE(
            "completion validation",
            "The inline checkpoint identifier duplicates a checkpoint already supplied by the runtime."),
    CHECKPOINT_IDENTIFIER(
            "completion validation",
            "The checkpoint identifier is invalid. Use a valid identifier, not a path or external reference."),
    CHECKPOINT_SIZE("completion validation", "Checkpoint content must be between 1 and 65,536 UTF-8 bytes."),
    CHECKPOINT_DANGLING("completion validation", "The outcome names a checkpoint that was not supplied."),
    CHECKPOINT_UNREFERENCED(
            "completion validation", "A checkpoint was supplied, but the outcome does not reference it."),
    CHECKPOINT_REQUIRED("completion validation", "A waiting outcome must reference a supplied checkpoint."),
    COMPLETION_INTERNAL(
            "completion validation",
            "An unexpected error occurred while validating the completion. The exact cause could not be determined."),
    OUTCOME_BYTES("controller validation", "The encoded outcome exceeded the controller's admitted result size limit."),
    OUTCOME_SUMMARY("controller validation", "The outcome summary is missing, blank, or exceeds its size limit."),
    OUTCOME_REASON(
            "controller validation", "The outcome reason is missing where required, blank, or exceeds its size limit."),
    OUTCOME_NEXT_EVALUATION(
            "controller validation",
            "The requested next evaluation is not allowed for this status or is not a valid future UTC instant."),
    OUTCOME_CONTINUATION("controller validation", "The task does not permit the requested continuation."),
    OUTCOME_REFERENCE(
            "controller validation",
            "An outcome reference is invalid or does not identify a resource owned by this run."),
    OUTCOME_REJECTED(
            "controller validation",
            "The controller rejected the outcome. The exact validation check could not be determined."),
    REQUIRED_REPORT_UNAVAILABLE(
            "controller validation",
            "The outcome said the task completed, but the controller did not have a publication receipt for its required report.");

    private final String phase;
    private final String detail;

    TaskFailure(final String phase, final String detail) {
        this.phase = phase;
        this.detail = detail;
    }

    public String phase() {
        return phase;
    }

    public String detail() {
        return detail;
    }
}
