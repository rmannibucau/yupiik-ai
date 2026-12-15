/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;

import io.yupiik.fusion.json.JsonException;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.task.TaskFailure;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Untrusted inline continuation data, not evidence, usage or execution authority. */
public record BestieTaskCompletion(TaskOutcome outcome, Map<String, String> checkpoints) {
    public static final String INVALID_COMPLETION = "invalid-completion";
    private static final Set<String> OUTCOME_FIELDS =
            Set.of("status", "summary", "artifacts", "evidence", "checkpoint", "reason", "nextEvaluation");

    public BestieTaskCompletion {
        require(outcome != null, "task outcome");
        checkpoints = boundedCheckpoints(checkpoints);
        // This path has no artifact store. Never promote model claims into trusted tool evidence.
        check(outcome.artifacts() != null && outcome.artifacts().isEmpty(), TaskFailure.ARTIFACTS);
        check(outcome.evidence() != null && outcome.evidence().isEmpty(), TaskFailure.EVIDENCE);
        if (outcome.checkpoint() != null) {
            checkIdentifier(outcome.checkpoint());
            check(checkpoints.containsKey(outcome.checkpoint()), TaskFailure.CHECKPOINT_DANGLING);
        }
        check(checkpoints.isEmpty() || outcome.checkpoint() != null, TaskFailure.CHECKPOINT_UNREFERENCED);
        check(
                outcome.status() != TaskOutcome.Status.WAITING || outcome.checkpoint() != null,
                TaskFailure.CHECKPOINT_REQUIRED);
    }

    public static BestieTaskCompletion decodeOrFailure(
            final JsonMapper mapper,
            final String answer,
            final long maxBytes,
            final Map<String, String> runtimeCheckpoints) {
        try {
            return decode(mapper, answer, maxBytes, runtimeCheckpoints);
        } catch (final Rejected rejected) {
            return failure(rejected.failure, true);
        } catch (final RuntimeException unexpected) {
            return failure(TaskFailure.COMPLETION_INTERNAL, false);
        }
    }

    static BestieTaskCompletion failure(final TaskFailure failure, final boolean invalidCompletion) {
        return failure(failure, invalidCompletion, null);
    }

    static BestieTaskCompletion failure(
            final TaskFailure failure, final boolean invalidCompletion, final List<String> failureExcerpt) {
        return new BestieTaskCompletion(
                new TaskOutcome(
                        TaskOutcome.Status.FAILED,
                        invalidCompletion ? "Invalid task completion response" : "Agent did not complete the task",
                        List.of(),
                        List.of(),
                        null,
                        invalidCompletion ? INVALID_COMPLETION : null,
                        null,
                        failure,
                        failureExcerpt),
                Map.of());
    }

    /** The complete envelope, including escaped checkpoint content, shares the existing result ceiling. */
    public static BestieTaskCompletion decode(
            final JsonMapper mapper,
            final String answer,
            final long maxBytes,
            final Map<String, String> runtimeCheckpoints) {
        check(answer != null && !answer.isBlank(), TaskFailure.MISSING_OUTPUT);
        check(answer.getBytes(StandardCharsets.UTF_8).length <= maxBytes, TaskFailure.OUTPUT_TOO_LARGE);
        final Object decoded;
        try {
            decoded = mapper.fromString(Object.class, answer);
        } catch (final JsonException invalid) {
            throw new Rejected(TaskFailure.INVALID_JSON);
        }
        check(decoded instanceof Map<?, ?>, TaskFailure.EXPECTED_OBJECT);
        final var object = (Map<?, ?>) decoded;
        final Map<?, ?> outcome;
        final var checkpoints = new LinkedHashMap<>(boundedCheckpoints(runtimeCheckpoints));
        if (object.containsKey("outcome")) {
            check(object.keySet().equals(Set.of("outcome", "checkpoints")), TaskFailure.ENVELOPE_FIELDS);
            check(object.get("outcome") instanceof Map<?, ?>, TaskFailure.ENVELOPE_OUTCOME);
            outcome = (Map<?, ?>) object.get("outcome");
            check(object.get("checkpoints") instanceof Map<?, ?>, TaskFailure.CHECKPOINT_OBJECT);
            final var inline = (Map<?, ?>) object.get("checkpoints");
            check(inline.size() <= 1, TaskFailure.CHECKPOINT_CAPACITY);
            inline.forEach((id, content) -> {
                check(id instanceof String && content instanceof String, TaskFailure.CHECKPOINT_VALUE);
                check(!checkpoints.containsKey(id), TaskFailure.CHECKPOINT_DUPLICATE);
                checkpoints.put((String) id, (String) content);
            });
        } else {
            outcome = object;
        }
        check(OUTCOME_FIELDS.containsAll(outcome.keySet()), TaskFailure.OUTCOME_FIELDS);
        check(
                outcome.get("status") instanceof String status
                        && Set.of("completed", "failed", "waiting", "blocked").contains(status),
                TaskFailure.OUTCOME_STATUS);
        check(outcome.get("artifacts") instanceof List<?> artifacts && artifacts.isEmpty(), TaskFailure.ARTIFACTS);
        check(outcome.get("evidence") instanceof List<?> evidence && evidence.isEmpty(), TaskFailure.EVIDENCE);
        final TaskOutcome parsed;
        try {
            parsed = mapper.fromString(TaskOutcome.class, mapper.toString(outcome));
        } catch (final JsonException | IllegalArgumentException invalid) {
            throw new Rejected(TaskFailure.OUTCOME_SCHEMA);
        }
        return new BestieTaskCompletion(parsed, checkpoints);
    }

    /** Same capacity, ID grammar and UTF-8 byte bounds as coordinator checkpoint admission. */
    public static Map<String, String> boundedCheckpoints(final Map<String, String> checkpoints) {
        check(checkpoints != null && checkpoints.size() <= 1, TaskFailure.CHECKPOINT_CAPACITY);
        checkpoints.forEach((id, content) -> {
            checkIdentifier(id);
            check(content != null, TaskFailure.CHECKPOINT_VALUE);
            final var bytes = content.getBytes(StandardCharsets.UTF_8).length;
            check(bytes > 0 && bytes <= 65536, TaskFailure.CHECKPOINT_SIZE);
        });
        return Map.copyOf(checkpoints);
    }

    private static void checkIdentifier(final String id) {
        try {
            identifier(id, "checkpoint reference");
        } catch (final IllegalArgumentException invalid) {
            throw new Rejected(TaskFailure.CHECKPOINT_IDENTIFIER);
        }
    }

    private static void check(final boolean valid, final TaskFailure failure) {
        if (!valid) {
            throw new Rejected(failure);
        }
    }

    private static final class Rejected extends IllegalArgumentException {
        private final TaskFailure failure;

        private Rejected(final TaskFailure failure) {
            super(failure.detail());
            this.failure = failure;
        }
    }
}
