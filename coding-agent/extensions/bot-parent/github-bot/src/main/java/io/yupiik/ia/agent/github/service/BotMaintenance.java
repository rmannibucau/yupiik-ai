/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.github.service;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.github.configuration.GithubBotConfiguration;
import io.yupiik.ia.agent.github.context.AssessmentBase;
import io.yupiik.ia.agent.github.model.TaskDocument;
import io.yupiik.ia.agent.github.model.TaskKind;
import io.yupiik.ia.agent.github.model.TaskState;
import io.yupiik.ia.agent.github.store.TaskStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Local task expiration and terminal task retention. Durable invocation receipts are never purged. */
@ApplicationScoped
public class BotMaintenance {
    private static final Logger LOGGER = Logger.getLogger(BotMaintenance.class.getName());
    private static final Duration PUBLISHING_MAX_AGE = Duration.ofHours(24);
    private static final Pattern TASK_ID = Pattern.compile("[a-zA-Z0-9-]+");
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{40}");
    private static final Set<String> READ_SIDE_RECOVERY = Set.of(
            "assessmentBaseBranch",
            "assessmentBaseSha",
            "assessmentEmptyRepository",
            "contextStorage",
            "fixRequest",
            "fixTarget",
            "fixUpstreamSnapshots",
            "publishingStagedAt");
    private final TaskStore store;
    private final Clock clock;
    private final TaskDiagnostics diagnostics;
    private final GithubBotConfiguration configuration;

    public BotMaintenance(
            final TaskStore store,
            final Clock clock,
            final TaskDiagnostics diagnostics,
            final GithubBotConfiguration configuration) {
        this.store = store;
        this.clock = clock;
        this.diagnostics = diagnostics;
        this.configuration = configuration;
    }

    public int purge(final Duration retention) {
        return purge(retention, false);
    }

    public int purge(final Duration retention, final boolean dryRun) {
        if (retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("Positive retention required");
        }
        final var now = clock.instant();
        final int expired = expirePublishing(now, dryRun);
        if (expired != 0) {
            LOGGER.info(() -> (dryRun ? "Would expire " : "Expired ") + expired + " unpublished tasks");
        }
        final var cutoff = now.minus(retention);
        return store.transaction(state -> {
            int removed = 0;
            final var entries = state.tasks().entrySet().iterator();
            while (entries.hasNext()) {
                final var entry = entries.next();
                final var task = entry.getValue();
                if (Set.of(TaskState.done, TaskState.failed).contains(task.state())
                        && task.attemptDirectory() == null
                        && task.completedAt() instanceof String completed
                        && Instant.parse(completed).isBefore(cutoff)) {
                    if (!dryRun) {
                        try {
                            diagnostics.delete(entry.getKey());
                        } catch (final IOException e) {
                            throw new UncheckedIOException("Unable to delete private task diagnostics", e);
                        }
                        entries.remove();
                    }
                    removed++;
                }
            }
            return removed;
        });
    }

    private int expirePublishing(final Instant now, final boolean dryRun) {
        final var cutoff = now.minus(PUBLISHING_MAX_AGE);
        final var candidates = store.transaction(state -> state.tasks().entrySet().stream()
                .filter(entry -> TASK_ID.matcher(entry.getKey()).matches()
                        && entry.getKey().equals(entry.getValue().id())
                        && expirationReason(entry.getValue().document(), cutoff) != null)
                .map(Map.Entry::getKey)
                .toList());
        if (dryRun) {
            return candidates.size(); // Advisory snapshot only; no task lock files are created for preview.
        }
        final var home = Path.of(configuration.home()).toAbsolutePath().normalize();
        int expired = 0;
        for (final var id : candidates) {
            // Same per-task lease and lock order as Worker. A state transaction alone would let
            // an active worker publish using its earlier snapshot, after we marked it failed.
            try (final var channel = FileChannel.open(
                            home.resolve("task-" + id + ".lock"),
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS);
                    final var lease = channel.tryLock()) {
                if (lease != null
                        && store.transaction(state -> {
                            final var current = state.tasks().get(id);
                            final var reason = current == null || !id.equals(current.id())
                                    ? null
                                    : expirationReason(current.document(), cutoff);
                            if (reason == null) {
                                return false;
                            }
                            current.state(TaskState.failed);
                            current.completedAt(now.toString());
                            current.lastError(reason);
                            current.result(null);
                            // Retain diagnostics, receipts and private attempt ownership. Worker can perform
                            // normal terminal cleanup without executing or publishing this task again.
                            return true;
                        })) {
                    expired++;
                }
            } catch (final OverlappingFileLockException active) {
                // Same-process worker or maintenance owns the lease; revisit next time.
            } catch (final IOException e) {
                throw new UncheckedIOException("Unable to fence publishing task expiration", e);
            }
        }
        return expired;
    }

    private static String expirationReason(final TaskDocument task, final Instant cutoff) {
        final var result = task.result();
        if (task.state() != TaskState.publishing
                || task.kind() == null
                || task.completedAt() != null
                || !olderThan(task.createdAt(), cutoff)
                || (task.startedAt() != null && !olderThan(task.startedAt(), cutoff))
                || result == null
                || result.prUrl() != null
                || result.reviewId() != null
                || task.publicationIntent() != null
                || task.publicationFailure() != null
                || task.reviewIntent() != null
                || task.reviewIntentSha() != null
                || task.discussionPublishIntent() != null
                || task.discussionPublishedUrl() != null
                || task.commentUrl() != null
                || task.reviewUrl() != null
                || task.prUrl() != null
                || task.forkProvisionIntent() != null
                || task.strictSolvePublication() != null
                || (task.runs() != null && !task.runs().isEmpty())) {
            return null;
        }
        final var recovery = task.recovery() == null ? Map.<String, Object>of() : task.recovery();
        if (!READ_SIDE_RECOVERY.containsAll(recovery.keySet())
                || !(recovery.get("publishingStagedAt") instanceof String stagedAt)
                || !olderThan(stagedAt, cutoff)
                || (task.lastFailure() != null && !olderThan(task.lastFailure().timestamp(), cutoff))) {
            // Includes every fixPublication journal, even one without CAS: object writes can precede CAS.
            return null;
        }
        final var pinnedFix = task.kind() == TaskKind.fix
                        && recovery.get("fixTarget") instanceof Map<?, ?> target
                        && target.get("headSha") instanceof String head
                        && SHA.matcher(head).matches()
                ? head
                : null;
        // A missing host claim is insufficient for compatibility agents that could write directly.
        // Fix and advisory execution are host-enforced read-only. For broker mode, require a
        // binding to the first and only launch (not a stale pin from a different attempt).
        final boolean neverLaunched = Integer.valueOf(0).equals(task.attempts())
                && task.startedAt() == null
                && task.runtimeId() == null
                && task.attemptDirectory() == null;
        if (!neverLaunched
                && pinnedFix == null
                && !AssessmentBase.isAssessment(task)
                && !firstBrokerAttempt(task, recovery)) {
            return null;
        }
        if (pinnedFix != null
                && task.id().equals(result.taskId())
                && result.failure() == null
                && result.replay() == null
                && result.strictSolve() != null
                && result.strictSolve().baseSha() != null
                && !pinnedFix.equals(result.strictSolve().baseSha())) {
            return "LegacyFixWrongBase";
        }
        return "UnpublishedTaskExpired";
    }

    private static boolean firstBrokerAttempt(final TaskDocument task, final Map<String, Object> recovery) {
        return Integer.valueOf(1).equals(task.attempts())
                && task.startedAt() != null
                && ("yca-" + task.id() + "-1").equals(task.runtimeId())
                && recovery.get("contextStorage") instanceof Map<?, ?> binding
                && task.id().equals(binding.get("taskId"))
                && task.runtimeId().equals(binding.get("runtime"))
                && binding.get("attempt") instanceof Number attempt
                && "1".equals(attempt.toString());
    }

    private static boolean olderThan(final String timestamp, final Instant cutoff) {
        try {
            return timestamp != null && Instant.parse(timestamp).isBefore(cutoff);
        } catch (final DateTimeParseException malformed) {
            return false;
        }
    }
}
