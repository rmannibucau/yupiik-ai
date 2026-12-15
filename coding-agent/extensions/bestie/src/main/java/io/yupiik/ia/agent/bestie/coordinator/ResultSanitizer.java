/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.ia.agent.bestie.task.TaskOutcome;
import io.yupiik.ia.agent.bestie.worker.WorkerProtocol;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.regex.Pattern;

/** Result structure and display hygiene; secret detection belongs to the shared core policy. */
public final class ResultSanitizer {
    private static final Pattern AUTH = Pattern.compile("(?i)\\b(?:Bearer|Basic)\\s+[A-Za-z0-9._~+/=:-]+");
    private static final Pattern USER_INFO = Pattern.compile("(?<=://)[^/@\\s]+@");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\r\\n\\t]]");
    private final PersistentContentSecrets secrets;

    /** The shared registry must retain current and previously exposed invocation credentials. */
    public ResultSanitizer(final PersistentContentSecrets secrets) {
        this.secrets = Objects.requireNonNull(secrets);
    }

    public WorkerProtocol.Completion sanitize(final WorkerProtocol.Completion completion) {
        Objects.requireNonNull(completion);
        final var value = completion.outcome();
        final var outcome = value == null
                ? null
                : new TaskOutcome(
                        value.status(),
                        text(value.summary()),
                        value.artifacts(),
                        value.evidence() == null
                                ? null
                                : value.evidence().stream()
                                        .map(item ->
                                                new TaskOutcome.Evidence(item.reference(), text(item.qualification())))
                                        .toList(),
                        value.checkpoint(),
                        text(value.reason()),
                        value.nextEvaluation(),
                        value.failure(),
                        value.failureExcerpt() != null
                                        && value.failureExcerpt()
                                                .equals(value.failureExcerpt().stream()
                                                        .map(this::text)
                                                        .toList())
                                ? value.failureExcerpt()
                                : null);
        final var checkpoints = new LinkedHashMap<String, String>();
        completion.checkpoints().forEach((id, content) -> checkpoints.put(id, text(content)));
        return new WorkerProtocol.Completion(
                outcome, checkpoints, completion.terminationQualified(), completion.effectsResolved());
    }

    private String text(final String value) {
        if (value == null) {
            return null;
        }
        var result = secrets.redact(value);
        result = AUTH.matcher(result).replaceAll("[redacted-auth]");
        result = USER_INFO.matcher(result).replaceAll("[redacted]@");
        return CONTROL.matcher(result).replaceAll("");
    }
}
