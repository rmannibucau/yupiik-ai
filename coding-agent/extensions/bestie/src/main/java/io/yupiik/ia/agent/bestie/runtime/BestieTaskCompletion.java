/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Untrusted inline continuation data, not evidence, usage or execution authority. */
public record BestieTaskCompletion(TaskOutcome outcome, Map<String, String> checkpoints) {
    private static final Set<String> OUTCOME_FIELDS =
            Set.of("status", "summary", "artifacts", "evidence", "checkpoint", "reason", "nextEvaluation");

    public BestieTaskCompletion {
        require(outcome != null, "task outcome");
        checkpoints = boundedCheckpoints(checkpoints);
        // This path has no artifact store. Never promote model claims into trusted tool evidence.
        require(outcome.artifacts() != null && outcome.artifacts().isEmpty(), "task artifacts unavailable");
        require(outcome.evidence() != null && outcome.evidence().isEmpty(), "task evidence unavailable");
        if (outcome.checkpoint() != null) {
            identifier(outcome.checkpoint(), "checkpoint reference");
            require(checkpoints.containsKey(outcome.checkpoint()), "dangling checkpoint reference");
        }
        require(checkpoints.isEmpty() || outcome.checkpoint() != null, "unreferenced checkpoint");
        require(outcome.status() != TaskOutcome.Status.WAITING || outcome.checkpoint() != null, "waiting.checkpoint");
    }

    /** The complete envelope, including escaped checkpoint content, shares the existing result ceiling. */
    public static BestieTaskCompletion decode(
            final JsonMapper mapper,
            final String answer,
            final long maxBytes,
            final Map<String, String> runtimeCheckpoints) {
        require(answer != null && answer.getBytes(StandardCharsets.UTF_8).length <= maxBytes, "task result bytes");
        final var decoded = mapper.fromString(Object.class, answer);
        require(decoded instanceof Map<?, ?>, "task completion object");
        final var object = (Map<?, ?>) decoded;
        final Map<?, ?> outcome;
        final var checkpoints = new LinkedHashMap<>(boundedCheckpoints(runtimeCheckpoints));
        if (object.containsKey("outcome")) {
            require(object.keySet().equals(Set.of("outcome", "checkpoints")), "completion fields");
            require(object.get("outcome") instanceof Map<?, ?>, "completion outcome");
            outcome = (Map<?, ?>) object.get("outcome");
            require(object.get("checkpoints") instanceof Map<?, ?>, "completion checkpoints");
            final var inline = (Map<?, ?>) object.get("checkpoints");
            require(inline.size() <= 1, "checkpoint capacity");
            inline.forEach((id, content) -> {
                require(id instanceof String && content instanceof String, "inline checkpoint strings");
                require(!checkpoints.containsKey(id), "duplicate checkpoint reference");
                checkpoints.put((String) id, (String) content);
            });
        } else {
            outcome = object;
        }
        require(OUTCOME_FIELDS.containsAll(outcome.keySet()), "outcome fields");
        return new BestieTaskCompletion(mapper.fromString(TaskOutcome.class, mapper.toString(outcome)), checkpoints);
    }

    /** Same capacity, ID grammar and UTF-8 byte bounds as coordinator checkpoint admission. */
    public static Map<String, String> boundedCheckpoints(final Map<String, String> checkpoints) {
        require(checkpoints != null && checkpoints.size() <= 1, "checkpoint capacity");
        checkpoints.forEach((id, content) -> {
            identifier(id, "checkpoint reference");
            require(content != null, "checkpoint content");
            final var bytes = content.getBytes(StandardCharsets.UTF_8).length;
            require(bytes > 0 && bytes <= 65536, "checkpoint size");
        });
        return Map.copyOf(checkpoints);
    }
}
