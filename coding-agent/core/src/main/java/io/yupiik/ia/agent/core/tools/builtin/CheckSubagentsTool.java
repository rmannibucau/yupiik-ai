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
package io.yupiik.ia.agent.core.tools.builtin;

import static io.yupiik.ia.agent.core.tools.ToolArgs.arg;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.SubagentRegistry;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

@ApplicationScoped
public class CheckSubagentsTool implements EmbeddedTool {
    /**
     * Default bound on an initial blocking {@code collect} wait (ms). After a pending result,
     * repeated waits for that invocation are coalesced up to {@link #MAX_WAIT_CAP_MS}, with
     * cancellation checked throughout. A hung sub-agent therefore cannot pin the parent indefinitely.
     */
    private static final long DEFAULT_MAX_WAIT_MS = 30_000L;

    private static final long MAX_WAIT_CAP_MS = 300_000L;

    private final Map<String, Long> pendingInvocations = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, Long> eldest) {
            return size() > 1024;
        }
    });

    private final SubagentRegistry subagentRegistry;
    private final JsonMapper mapper;

    public CheckSubagentsTool(final SubagentRegistry subagentRegistry, final JsonMapper mapper) {
        this.subagentRegistry = subagentRegistry;
        this.mapper = mapper;
    }

    protected CheckSubagentsTool() {
        this.subagentRegistry = null;
        this.mapper = null;
    }

    @Override
    public String name() {
        return "check_subagents";
    }

    @Override
    public String description(final Path workdir) {
        return "Monitor and manage sub-agents spawned by the current session. "
                + "Actions: 'poll' (list children + status, invocation and resumability), 'collect' (block up to max_wait_ms, default "
                + DEFAULT_MAX_WAIT_MS / 1000
                + "s, until the sub-agent finishes, then return its summary; returns status='pending' if the wait "
                + "expires), 'cancel' (terminate), 'resume' (explicitly continue an owned budget-exhausted child). "
                + "Budget exhaustion returns partial results with completed=false; collection does not resume work. "
                + "Select a direct child by ID or exact name, as with /subagents; IDs take precedence and ambiguous names require an ID. "
                + "Prefer 'collect' over 'poll'. After pending, do independent work and await automatic notification; "
                + "repeated collection of the same running invocation coalesces into a cancellable wait of up to 300s.";
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.AGENT;
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "action", Schemas.str("Action to perform: 'poll', 'collect', 'cancel', or 'resume'."),
                        "subagent_id",
                                Schemas.str(
                                        "Sub-agent ID or exact name (required for 'collect', 'cancel', and 'resume'). IDs take precedence; duplicate names require an ID."),
                        "expected_invocation",
                                Map.of(
                                        "type",
                                        List.of("integer", "string"),
                                        "description",
                                        "Optional current invocation for resume; stale invocations are refused."),
                        "max_wait_ms",
                                Schemas.str("Initial milliseconds to block a 'collect' for a still-running "
                                        + "sub-agent (default " + DEFAULT_MAX_WAIT_MS
                                        + "). After pending, repeated waits for that invocation coalesce up to "
                                        + MAX_WAIT_CAP_MS + "ms; cancellation remains available.")),
                "action");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        // A zero session cap blocks admission, not management of existing children.
        if (!subagentRegistry.enabled()) {
            return ToolResult.error("Sub-agents are disabled.");
        }
        final var parentSessionId = context == null ? null : context.sessionId();
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return ToolResult.error("A parent session is required to check sub-agents.");
        }
        final var action = arg(args, "action");
        if (action == null || action.isBlank()) {
            return ToolResult.error("action is required (poll, collect, cancel, resume)");
        }

        var subagentId = arg(args, "subagent_id");
        if (List.of("collect", "cancel", "resume").contains(action) && subagentId != null && !subagentId.isBlank()) {
            // The slash-command resolver permits global IDs for inspection. Management must only
            // resolve direct children, and ambiguity diagnostics must never expose other sessions.
            final var matches = subagentRegistry.resolve(parentSessionId, subagentId).stream()
                    .filter(state -> parentSessionId.equals(state.parentSessionId()))
                    .toList();
            if (matches.size() > 1) {
                return ToolResult.error(subagentRegistry.selectionError(subagentId, matches));
            }
            if (matches.size() == 1) {
                subagentId = matches.getFirst().id();
            }
            // Keep unmatched references unchanged so collect can still read evicted results by ID.
        }

        return switch (action) {
            case "poll" -> poll(parentSessionId);
            // collect may block: honour the running turn's cancellation probe so an Esc/interrupt
            // during the wait surfaces as a cancellation of the collect, never as a spurious failure
            case "collect" -> collect(parentSessionId, subagentId, maxWaitMs(args), context.cancelled());
            case "cancel" -> cancel(parentSessionId, subagentId);
            case "resume" -> resume(parentSessionId, subagentId, args, context);
            default -> ToolResult.error("Invalid action: " + action + " (must be poll, collect, cancel, or resume)");
        };
    }

    private long maxWaitMs(final Map<String, Object> args) {
        final var raw = arg(args, "max_wait_ms");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_WAIT_MS;
        }
        try {
            return Math.min(Math.max(0L, Long.parseLong(raw)), MAX_WAIT_CAP_MS);
        } catch (final NumberFormatException e) {
            return DEFAULT_MAX_WAIT_MS;
        }
    }

    private ToolResult poll(final String parentSessionId) {
        final var active = subagentRegistry.listAll(parentSessionId);
        final var list = new ArrayList<Map<String, Object>>();
        for (final var state : active) {
            final var result = state.result();
            final var entry = new LinkedHashMap<String, Object>(Map.of(
                    "id", state.id(),
                    "task", state.task(),
                    "started_at", state.startedAt(),
                    "status",
                            result == null ? "running" : result.status().name().toLowerCase(Locale.ROOT),
                    "invocation", state.invocation(),
                    "resumable", result != null && result.resumable()));
            entry.put("name", state.name());
            list.add(entry);
        }
        try {
            return ToolResult.ok(mapper.toString(Map.of("subagents", list)));
        } catch (final RuntimeException e) {
            return ToolResult.error("Failed to serialize result: " + e.getMessage());
        }
    }

    private ToolResult collect(
            final String parentSessionId,
            final String subagentId,
            final long maxWaitMs,
            final BooleanSupplier cancelled) {
        if (subagentId == null || subagentId.isBlank()) {
            return ToolResult.error("subagent_id is required for collect action");
        }
        final var stateOpt = subagentRegistry.get(parentSessionId, subagentId);
        if (stateOpt.isEmpty()) {
            final var cached = subagentRegistry.collect(parentSessionId, subagentId);
            if (cached.isPresent()) {
                return result(parentSessionId, cached.get(), subagentId);
            }
            return ToolResult.error("Sub-agent not found: " + subagentId);
        }
        final var state = stateOpt.get();
        final var invocation = state.invocation();
        // A repeated short collect must not buy another model round every second. Coalesce
        // subsequent waits for this invocation inside the tool, bounded and still cancellable.
        final var waitMs =
                Long.valueOf(invocation).equals(pendingInvocations.get(subagentId)) ? MAX_WAIT_CAP_MS : maxWaitMs;
        if (!state.isDone()) {
            final long deadline = System.nanoTime() + waitMs * 1_000_000L;
            while (!state.isDone() && System.nanoTime() < deadline) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    return serialized(
                            Map.of(
                                    "subagent_id",
                                    subagentId,
                                    "status",
                                    "cancelled",
                                    "completed",
                                    false,
                                    "invocation",
                                    invocation,
                                    "resumable",
                                    false),
                            false);
                }
                sleep(50L);
            }
            if (!state.isDone()) {
                pendingInvocations.put(subagentId, invocation);
                return serialized(
                        Map.of(
                                "subagent_id",
                                subagentId,
                                "status",
                                "pending",
                                "invocation",
                                invocation,
                                "resumable",
                                false,
                                "waited_ms",
                                waitMs,
                                "hint",
                                "The sub-agent is still running. You will be notified automatically when it finishes; "
                                        + "proceed with independent work and do not poll or collect again while waiting."),
                        true);
            }
        }
        pendingInvocations.remove(subagentId, invocation);
        // Exhausted results remain inspectable until explicit resume/cancel, but their summary
        // shares the same one-shot delivery claim as automatic notifications.
        final var partial = state.result();
        if (partial != null && partial.budgetExhausted()) {
            return result(parentSessionId, partial, subagentId);
        }
        final var resultOpt = subagentRegistry.collect(parentSessionId, subagentId);
        if (resultOpt.isEmpty()) {
            return ToolResult.error("Sub-agent has no result: " + subagentId);
        }
        return result(parentSessionId, resultOpt.get(), subagentId);
    }

    private ToolResult serialized(final Map<String, Object> payload, final boolean pending) {
        try {
            final var output = mapper.toString(payload);
            return pending ? ToolResult.pending(output) : ToolResult.ok(output);
        } catch (final RuntimeException e) {
            return ToolResult.error("Failed to serialize result: " + e.getMessage());
        }
    }

    private ToolResult result(
            final String parentSessionId, final SubagentRegistry.SubagentResult result, final String subagentId) {
        final var payload = new LinkedHashMap<String, Object>();
        payload.put("subagent_id", subagentId);
        payload.put("status", result.status().name().toLowerCase(Locale.ROOT));
        payload.put("completed", !result.budgetExhausted());
        payload.put("invocation", result.invocation());
        payload.put("resumable", result.resumable());
        final var claimed = subagentRegistry.claimResultDelivery(parentSessionId, subagentId, result.invocation());
        payload.put("summary_delivered", claimed);
        if (claimed) {
            payload.put("summary", result.summary());
            payload.put("artifacts", result.artifacts());
        } else {
            payload.put("hint", "This invocation's summary was already delivered to the parent; use that result.");
        }
        if (claimed && result.error() != null) {
            payload.put(result.budgetExhausted() ? "reason" : "error", result.error());
        }
        try {
            final var output = mapper.toString(payload);
            return result.success() || result.budgetExhausted() ? ToolResult.ok(output) : ToolResult.error(output);
        } catch (final RuntimeException e) {
            return ToolResult.error("Failed to serialize result: " + e.getMessage());
        }
    }

    private ToolResult resume(
            final String parentSessionId,
            final String subagentId,
            final Map<String, Object> args,
            final ToolContext context) {
        if (subagentId == null || subagentId.isBlank()) {
            return ToolResult.error("subagent_id is required for resume action");
        }
        final var state = subagentRegistry.get(parentSessionId, subagentId).orElse(null);
        if (state == null) {
            return ToolResult.error("Sub-agent not found: " + subagentId);
        }
        if (context.cancelled().getAsBoolean() || context.callCancelled().getAsBoolean()) {
            return ToolResult.error("Resume refused: parent turn is cancelled.");
        }
        final long expected;
        try {
            final var raw = args.get("expected_invocation");
            expected = raw == null ? state.invocation() : new BigDecimal(raw.toString()).longValueExact();
            if (expected < 1) {
                return ToolResult.error("expected_invocation must be a positive integer");
            }
        } catch (final NumberFormatException | ArithmeticException invalid) {
            return ToolResult.error("expected_invocation must be a positive integer");
        }
        final var admitted = subagentRegistry.resume(parentSessionId, subagentId, expected);
        if (!admitted.admitted()) {
            return ToolResult.error(
                    "Resume refused: " + admitted.reason().name().toLowerCase(Locale.ROOT));
        }
        try {
            return ToolResult.ok(mapper.toString(Map.of(
                    "subagent_id",
                    subagentId,
                    "invocation",
                    admitted.state().invocation(),
                    "status",
                    "running",
                    "completed",
                    false,
                    "resumable",
                    false)));
        } catch (final RuntimeException e) {
            return ToolResult.error("Failed to serialize result: " + e.getMessage());
        }
    }

    private static void sleep(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ToolResult cancel(final String parentSessionId, final String subagentId) {
        if (subagentId == null || subagentId.isBlank()) {
            return ToolResult.error("subagent_id is required for cancel action");
        }
        final var stateOpt = subagentRegistry.get(parentSessionId, subagentId);
        if (stateOpt.isEmpty()) {
            return ToolResult.error("Sub-agent not found: " + subagentId);
        }
        final var state = stateOpt.get();
        if (state.isDone() && (state.result() == null || !state.result().budgetExhausted())) {
            try {
                return ToolResult.ok(mapper.toString(Map.of(
                        "subagent_id",
                        subagentId,
                        "cancelled",
                        false,
                        "reason",
                        "already completed",
                        "invocation",
                        state.invocation(),
                        "resumable",
                        false)));
            } catch (final RuntimeException e) {
                return ToolResult.error("Failed to serialize result: " + e.getMessage());
            }
        }
        subagentRegistry.cancel(parentSessionId, subagentId);
        try {
            return ToolResult.ok(mapper.toString(Map.of(
                    "subagent_id",
                    subagentId,
                    "cancelled",
                    true,
                    "status",
                    "cancelled",
                    "invocation",
                    state.invocation(),
                    "resumable",
                    false)));
        } catch (final RuntimeException e) {
            return ToolResult.error("Failed to serialize result: " + e.getMessage());
        }
    }
}
