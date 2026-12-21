/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.MAX_BYTES;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.freeze;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.json.JsonOthers;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Durable at-most-once web dispatch admission in the owner's shared journal, not a second store.
 * A claim's input binding lives in the journal frame and survives blob purge/checkpoint.
 * Missing/purged outcomes and interrupted claims are uncertain forever, never dispatch candidates.
 * The journal must not be rolled back or replaced with an older independent copy.
 */
public final class BestieForegroundReceipts {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final String CLAIM = "foreground-web-claim";
    private static final String OUTCOME = "foreground-web-outcome";
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public BestieForegroundReceipts(final BestieJournal journal, final JsonMapper mapper) {
        this.mapper = mapper;
        this.journal = Objects.requireNonNull(journal);
    }

    public enum RejectionReason {
        ADMISSION_DENIED("admission-denied"),
        AUTHORIZATION_LOST("authorization-lost"),
        FOREGROUND_BUSY("foreground-busy"),
        SIDE_TARGET_UNAVAILABLE("side-target-unavailable");

        private final String code;

        RejectionReason(final String code) {
            this.code = code;
        }

        private static RejectionReason fromCode(final Object code) {
            for (final var reason : values()) {
                if (reason.code.equals(code)) {
                    return reason;
                }
            }
            return null;
        }
    }

    /** Assistant text and an optional bounded rejection code, never raw errors, tool output or credentials. */
    public record Result(
            String requestId,
            String status,
            String sessionId,
            List<String> assistantTexts,
            RejectionReason rejectionReason) {
        public Result(
                final String requestId,
                final String status,
                final String sessionId,
                final List<String> assistantTexts) {
            this(requestId, status, sessionId, assistantTexts, null);
        }

        public Result {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(status);
            Objects.requireNonNull(sessionId);
            assistantTexts = List.copyOf(assistantTexts);
            if (!"rejected".equals(status)) {
                rejectionReason = null;
            }
        }

        static Result rejected(final String requestId, final RejectionReason reason) {
            return new Result(requestId, "rejected", "", List.of(), reason);
        }

        public Map<String, Object> jsonValue() {
            if (rejectionReason != null) {
                return Map.of(
                        "requestId",
                        requestId,
                        "status",
                        status,
                        "sessionId",
                        sessionId,
                        "assistantTexts",
                        assistantTexts,
                        "rejectionReason",
                        rejectionReason.code);
            }
            return Map.of(
                    "requestId", requestId, "status", status, "sessionId", sessionId, "assistantTexts", assistantTexts);
        }
    }

    /**
     * Only the writer receiving an unambiguous new claim acknowledgment may call work.
     * A fresh random claim payload prevents two processes sharing a request ID from both winning
     * the journal's otherwise idempotent PUT. Never adopt a claim after an acknowledgment failure.
     * Call only with explicitly authenticated human input, after capability/body validation.
     */
    public Result execute(
            final String requestId, final BestieForegroundCommand.Conf input, final Supplier<Result> work) {
        validate(requestId, input);
        final var binding = binding(input);
        final var claimId = hash("foreground-web-claim:" + requestId);
        final var outcomeId = hash("foreground-web-outcome:" + requestId);
        final var nonce = UUID.randomUUID().toString().getBytes(UTF_8);
        for (var attempt = 0; attempt < 16; attempt++) {
            final var state = journal.snapshot();
            final var existing = find(state, claimId);
            if (existing != null) {
                requireBinding(existing, CLAIM, binding);
                return outcome(state, outcomeId, binding, requestId);
            }
            try {
                journal.commit(claimId, state.revision(), CLAIM, binding, nonce);
            } catch (final BestieJournal.JournalException failure) {
                if ("stale-revision".equals(failure.code()) || "invalid-definition".equals(failure.code())) {
                    // A rival can win between snapshot and commit. Reload, never dispatch its claim.
                    continue;
                }
                return uncertain(requestId);
            } catch (final RuntimeException failure) {
                return uncertain(requestId);
            }
            Result result;
            try {
                result = Objects.requireNonNull(work.get());
                if (!requestId.equals(result.requestId())) {
                    throw new IllegalArgumentException("Receipt identity mismatch");
                }
            } catch (final RuntimeException failure) {
                result = uncertain(requestId);
            }
            return publish(outcomeId, binding, result);
        }
        throw new IllegalStateException("Foreground journal is busy; retry the same request identity");
    }

    /** Model-free lookup. Absence never grants dispatch authority; use the same ID for any explicit retry. */
    public Result inspect(final String requestId, final BestieForegroundCommand.Conf input) {
        validate(requestId, input);
        final var binding = binding(input);
        final var state = journal.snapshot();
        final var claim = find(state, hash("foreground-web-claim:" + requestId));
        if (claim == null) {
            return new Result(requestId, "absent", "", List.of());
        }
        requireBinding(claim, CLAIM, binding);
        return outcome(state, hash("foreground-web-outcome:" + requestId), binding, requestId);
    }

    private Result publish(final String id, final String binding, final Result result) {
        final var bytes = mapper.toBytes(
                result.rejectionReason() == null
                        ? new StoredOutcome(
                                result.requestId(), result.status(), result.sessionId(), result.assistantTexts())
                        : new StoredRejection(
                                result.requestId(),
                                result.status(),
                                result.sessionId(),
                                result.assistantTexts(),
                                result.rejectionReason().code));
        for (var attempt = 0; attempt < 16; attempt++) {
            try {
                journal.commit(id, journal.snapshot().revision(), OUTCOME, binding, bytes);
                return result;
            } catch (final BestieJournal.JournalException failure) {
                if ("stale-revision".equals(failure.code())) {
                    continue;
                }
                return uncertain(result.requestId());
            } catch (final RuntimeException failure) {
                return uncertain(result.requestId());
            }
        }
        return uncertain(result.requestId());
    }

    private Result outcome(
            final BestieJournal.Snapshot state, final String id, final String binding, final String requestId) {
        final var entry = find(state, id);
        if (entry == null) {
            return uncertain(requestId);
        }
        requireBinding(entry, OUTCOME, binding);
        try {
            final var json = new String(journal.readBlob(entry.digests().getFirst()), UTF_8);
            if (json.length() > MAX_BYTES) {
                return uncertain(requestId);
            }
            try (final var strict = mapper.as(JsonMapper.Configuring.class)
                    .orElseThrow()
                    .rejectDuplicateKeys(true)
                    .rejectTrailingTokens(true)
                    .rejectIncompatibleValues(true)
                    .maxDepth(64)
                    .build()) {
                final var value = strict.fromString(ReplayOutcome.class, json);
                // Preserve legacy validation even for ignored members, including the stored requestId.
                // Only the claim identity is authoritative; unrecognized rejection codes are ignored.
                freeze(value.legacyFields());
                return new Result(
                        requestId,
                        value.status(),
                        value.sessionId(),
                        value.assistantTexts(),
                        RejectionReason.fromCode(value.legacyFields().get("rejectionReason")));
            }
        } catch (final RuntimeException unavailable) {
            return uncertain(requestId);
        }
    }

    @JsonModel
    record StoredOutcome(String requestId, String status, String sessionId, List<String> assistantTexts) {}

    @JsonModel
    record StoredRejection(
            String requestId, String status, String sessionId, List<String> assistantTexts, String rejectionReason) {}

    @JsonModel
    record ReplayOutcome(
            String status,
            String sessionId,
            List<String> assistantTexts,
            @JsonOthers Map<String, Object> legacyFields) {}

    private BestieJournal.Entry find(final BestieJournal.Snapshot state, final String id) {
        return state.entries().stream()
                .filter(entry -> entry.transactionId().equals(id))
                .findFirst()
                .orElse(null);
    }

    private void requireBinding(final BestieJournal.Entry entry, final String kind, final String binding) {
        if (entry.operation() != BestieJournal.Operation.PUT
                || !entry.kind().equals(kind)
                || !entry.entityId().equals(binding)) {
            throw new InputMismatchException();
        }
    }

    private void validate(final String requestId, final BestieForegroundCommand.Conf input) {
        if (requestId == null || !ID.matcher(requestId).matches()) {
            throw new IllegalArgumentException("A bounded stable request identity is required");
        }
        if (input == null
                || !input.send()
                || input.prompt() == null
                || input.prompt().isBlank()) {
            throw new IllegalArgumentException("Explicit human send and prompt required");
        }
    }

    private String binding(final BestieForegroundCommand.Conf input) {
        // JSON array is unambiguous, including null versus empty string and all CLI arguments.
        final var arguments = new ArrayList<>(Arrays.asList(
                input.prompt(),
                Boolean.toString(input.send()),
                input.resume(),
                input.project(),
                input.workingDir(),
                input.provider(),
                input.model(),
                input.remember()));
        // Preserve pre-profile claim bindings exactly. An omitted persona cannot reopen an
        // old claim; a named persona is additional bound input, not a retry of that claim.
        if (input.profile() != null) {
            arguments.add(input.profile());
        }
        return hash(mapper.toString(new ClaimBinding(arguments)));
    }

    @JsonModel
    record ClaimBinding(List<String> arguments) {}

    private static String hash(final String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Result uncertain(final String requestId) {
        return new Result(requestId, "uncertain", "", List.of());
    }

    public static final class InputMismatchException extends IllegalArgumentException {
        private InputMismatchException() {
            super("Request identity is already bound to different input");
        }
    }
}
