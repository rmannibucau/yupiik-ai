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
package io.yupiik.ia.agent.core.opentelemetry;

import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.lifecycle.Stop;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.TurnObservation;
import io.yupiik.ia.agent.core.configuration.OpenTelemetryConfiguration;
import io.yupiik.ia.agent.core.events.SessionEndedEvent;
import io.yupiik.ia.agent.core.events.SessionStartedEvent;
import io.yupiik.ia.agent.core.llm.ProviderRequestObservation;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.SessionCreated;
import io.yupiik.ia.agent.core.shell.ShellRegistered;
import io.yupiik.ia.agent.core.shell.ShellUnregistered;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Fusion-bus telemetry adapter. Only explicitly selected, content-free domain facts cross this boundary. */
@ApplicationScoped
public class OpenTelemetryObservers {
    private static final int MAX_ACTIVE_SPANS = 4_096;
    private static final long MAX_SPAN_AGE_NANOS = TimeUnit.DAYS.toNanos(1);
    private static final long MAX_SPAN_DURATION_MILLIS = TimeUnit.DAYS.toMillis(1);
    private static final Pattern SAFE_LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern SESSION = Pattern.compile("s[0-9a-f]{1,127}");
    private static final Set<String> EXTENSIONS =
            Set.of("bestie.run", "bestie.budget", "bestie.delivery", "bestie.worker.session");
    private static final Set<String> HASH_KEYS =
            Set.of("bestie.run.id", "bestie.task.id", "bestie.worker.id", "bestie.operation.id");
    private static final Set<String> NUMBER_KEYS = Set.of(
            "bestie.worker.generation",
            "bestie.run.invocation",
            "bestie.journal.revision",
            "bestie.budget.input_tokens",
            "bestie.budget.output_tokens");
    private static final Map<String, Set<String>> ENUM_KEYS = Map.of(
            "bestie.run.previous",
                    Set.of(
                            "NONE",
                            "QUEUED",
                            "PREPARING",
                            "RUNNING",
                            "FINISHING",
                            "CANCELLATION_PENDING",
                            "WAITING",
                            "BLOCKED",
                            "RECONCILIATION_REQUIRED",
                            "SUCCEEDED",
                            "FAILED",
                            "CANCELLED"),
            "bestie.run.status",
                    Set.of(
                            "QUEUED",
                            "PREPARING",
                            "RUNNING",
                            "FINISHING",
                            "CANCELLATION_PENDING",
                            "WAITING",
                            "BLOCKED",
                            "RECONCILIATION_REQUIRED",
                            "SUCCEEDED",
                            "FAILED",
                            "CANCELLED"),
            "bestie.budget.stage", Set.of("RESERVED", "SETTLED", "UNCERTAIN"),
            "bestie.delivery.status",
                    Set.of("DELIVERED", "UNCHANGED", "SUPPRESSED", "NOT_FOUND", "NOT_READY", "CONFLICT", "FAILED"),
            "bestie.worker.state", Set.of("CREATED", "OPENED", "CLOSED", "SCOPE_CLOSED"));
    private final OpenTelemetryConfiguration configuration;
    private final JsonMapper mapper;
    private final ExtendedHttpClient http;
    private final Clock clock;
    private final SecretRedactor redactor;
    private final SecretVault vault;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private volatile State state;
    private volatile Diagnostics stoppedDiagnostics = new Diagnostics(0, 0, 0, 0, null);

    /** Content-free local health, available even when the collector is unreachable or after Stop. */
    public record Diagnostics(
            long traceLockDrops,
            long traceFullDrops,
            long logLockDrops,
            long logFullDrops,
            OpenTelemetryClient.Diagnostics client) {}

    public Diagnostics diagnostics() {
        final var current = state;
        return current == null ? stoppedDiagnostics : current.diagnostics();
    }

    public OpenTelemetryObservers(
            final OpenTelemetryConfiguration configuration,
            final JsonMapper mapper,
            final ExtendedHttpClient http,
            final Clock clock,
            final SecretRedactor redactor,
            final SecretVault vault) {
        this.configuration = configuration;
        this.mapper = mapper;
        this.http = http;
        this.clock = clock;
        this.redactor = redactor;
        this.vault = vault;
    }

    public void onStart(@OnEvent @Order(Integer.MIN_VALUE + 1) final Start event) {
        lifecycle.lock();
        try {
            if (configuration.sdkDisabled() || state != null) {
                return;
            }
            validateProcessors();
            final var payloads = new OpenTelemetryPayloads(configuration.serviceName(), resourceAttributes());
            final var client = new OpenTelemetryClient(configuration, mapper, http);
            final var created = new State(client, payloads, now());
            state = created;
            created.start();
            Logger.getLogger("").addHandler(created.logs);
        } finally {
            lifecycle.unlock();
        }
    }

    public void onStop(@OnEvent @Order(Integer.MIN_VALUE + 1) final Stop event) {
        lifecycle.lock();
        try {
            final var current = state;
            state = null;
            if (current != null) {
                Logger.getLogger("").removeHandler(current.logs);
                current.logs.close();
                current.close();
                stoppedDiagnostics = current.diagnostics();
            }
        } finally {
            lifecycle.unlock();
        }
    }

    public void onTurn(@OnEvent final TurnObservation event) {
        final var current = state;
        if (current == null) {
            return;
        }
        final var key = "turn:" + event.turnId();
        if (event.phase() == TurnObservation.Phase.STARTED) {
            current.begin(
                    key,
                    event.sessionId(),
                    event.subagentId(),
                    null,
                    OpenTelemetryPayloads.unixNano(event.occurredAt()));
        } else {
            final var outcome =
                    event.outcome() == null ? "STOPPED" : event.outcome().name();
            current.metrics.counter("yca.turns", 1, Map.of("outcome", outcome, "resumed", event.resumed()));
            current.metrics.duration(
                    "yca.turn.duration", event.durationNanos() / 1_000_000, Map.of("outcome", outcome));
            current.finish(
                    key,
                    "agent.turn",
                    event.durationNanos(),
                    "FAILED".equals(outcome),
                    Map.of("outcome", outcome, "resumed", event.resumed()));
        }
    }

    public void onProvider(@OnEvent final ProviderRequestObservation event) {
        final var current = state;
        if (current == null) {
            return;
        }
        final var key = "request:" + event.requestId();
        if (event.phase() == ProviderRequestObservation.Phase.STARTED) {
            current.begin(
                    key,
                    event.sessionId(),
                    event.subagentId(),
                    event.turnId() == null ? null : "turn:" + event.turnId(),
                    OpenTelemetryPayloads.unixNano(event.occurredAt()));
            return;
        }
        final var labels = Map.<String, Object>of(
                "provider",
                label(event.providerId()),
                "model",
                label(event.model()),
                "kind",
                event.kind().name(),
                "outcome",
                event.outcome().name());
        current.metrics.counter("yca.provider.requests", 1, labels);
        current.metrics.counter("yca.provider.attempts", Math.max(0, event.attempts()), labels);
        current.metrics.counter("yca.provider.waits", Math.max(0, event.waits()), labels);
        current.metrics.duration("yca.provider.requested.wait", event.requestedWaitMillis(), labels);
        if (event.measuredWaitNanos() >= 0) {
            current.metrics.duration("yca.provider.wait.duration", event.measuredWaitNanos() / 1_000_000, labels);
        }
        if (event.firstOutputNanos() >= 0) {
            current.metrics.duration(
                    "yca.provider.first.output.duration", event.firstOutputNanos() / 1_000_000, labels);
        }
        current.metrics.duration("yca.provider.duration", event.durationNanos() / 1_000_000, labels);
        if (event.kind() == ProviderRequestObservation.Kind.AUXILIARY) {
            usage(current, event.usage(), Map.of("model", label(event.model()), "kind", "AUXILIARY"));
        }
        current.finish(
                key,
                "provider.request",
                event.durationNanos(),
                event.outcome() == ProviderRequestObservation.Outcome.FAILED,
                labels);
    }

    public void onAgent(@OnEvent final AgentEvent event) {
        final var current = state;
        if (current == null) {
            return;
        }
        if (event instanceof AgentEvent.LlmRequestCompleted completed) {
            final var labels = Map.<String, Object>of("model", label(completed.model()), "kind", "MAIN");
            current.metrics.counter("yca.llm.requests", 1, labels);
            usage(current, completed.usage(), labels);
        } else if (event instanceof AgentEvent.ToolTimingEvent timing) {
            final var labels =
                    Map.<String, Object>of("tool", label(timing.toolName()), "parallel", timing.parallelBatch());
            current.metrics.counter("yca.tools", 1, labels);
            current.metrics.duration("yca.tool.duration", timing.durationMs(), labels);
            current.instantSpan("tool.execute", event.sessionId(), event.subagentId(), timing.durationMs(), labels);
        } else if (event instanceof AgentEvent.TurnMetrics metrics) {
            // Counts and usage are owned by their completion events, never re-added from aggregates.
            current.metrics.duration("yca.turn.thinking.duration", metrics.thinkingDurationMs(), Map.of());
            current.metrics.duration("yca.turn.tools.wall.duration", metrics.toolDurationWallMs(), Map.of());
        } else if (event instanceof AgentEvent.CompactionPass pass) {
            final var key = "compaction:" + pass.sessionId() + ":" + pass.id();
            if (pass.status() == AgentEvent.CompactionPass.Status.STARTED) {
                current.begin(key, pass.sessionId(), pass.subagentId(), null, now());
            } else {
                final var labels = Map.<String, Object>of(
                        "outcome",
                        pass.status().name(),
                        "mode",
                        pass.mode() == null ? "NONE" : pass.mode().name());
                current.metrics.counter("yca.compactions", 1, labels);
                current.finish(
                        key,
                        "context.compaction",
                        -1,
                        pass.status() == AgentEvent.CompactionPass.Status.FAILED,
                        labels);
            }
        }
        // UsageUpdated, ToolDiagnostic, text, errors, notices, arguments and workdirs are not exported.
    }

    public void onSessionCreated(@OnEvent final SessionCreated event) {
        final var current = state;
        if (current != null) {
            current.metrics.counter("yca.sessions.created", 1, Map.of());
            current.instantSpan("session.create", event.sessionId(), null, 0, Map.of());
        }
    }

    public void onSessionStarted(@OnEvent final SessionStartedEvent event) {
        final var current = state;
        if (current != null) {
            current.metrics.counter("yca.sessions.opened", 1, Map.of());
        }
    }

    public void onSessionEnded(@OnEvent final SessionEndedEvent event) {
        final var current = state;
        if (current != null) {
            current.metrics.counter("yca.sessions.closed", 1, Map.of());
            current.removeSession(event.sessionId());
        }
    }

    public void onRegistered(@OnEvent final ShellRegistered event) {
        final var current = state;
        if (current != null) {
            current.shells(1);
        }
    }

    public void onUnregistered(@OnEvent final ShellUnregistered event) {
        final var current = state;
        if (current != null) {
            current.shells(-1);
        }
    }

    /** Content-free extension facts. Unknown names/keys/values are rejected, never stringified. */
    public void observe(final String name, final Map<String, Object> attributes) {
        final var current = state;
        if (current == null || !EXTENSIONS.contains(name) || attributes == null || attributes.size() > 24) {
            return;
        }
        final var safe = new LinkedHashMap<String, Object>();
        attributes.forEach((key, value) -> {
            if (HASH_KEYS.contains(key)
                    && value instanceof String hash
                    && HASH.matcher(hash).matches()) {
                safe.put(key, hash);
            } else if (ENUM_KEYS.containsKey(key)
                    && value instanceof String text
                    && ENUM_KEYS.get(key).contains(text)) {
                safe.put(key, text);
            } else if (NUMBER_KEYS.contains(key) && (value instanceof Long || value instanceof Integer)) {
                safe.put(key, value);
            } else if ("bestie.run.cancellation_requested".equals(key) && value instanceof Boolean) {
                safe.put(key, value);
            } else if ("session.id".equals(key)
                    && value instanceof String session
                    && SESSION.matcher(session).matches()) {
                safe.put(key, OpenTelemetryPayloads.identityHash(session));
            }
        });
        final var metricLabels = new LinkedHashMap<String, Object>();
        safe.forEach((key, value) -> {
            if (ENUM_KEYS.containsKey(key)) {
                metricLabels.put(key, value);
            }
        });
        current.metrics.counter("yca." + name + ".events", 1, metricLabels);
        if ("bestie.budget".equals(name) && safe.get("bestie.budget.stage") instanceof String stage) {
            for (final var tokenType : List.of("input", "output")) {
                if (safe.get("bestie.budget." + tokenType + "_tokens") instanceof Number tokens) {
                    current.metrics.counter(
                            "yca.bestie.budget.observed.tokens",
                            tokens.longValue(),
                            Map.of("stage", stage, "token.type", tokenType));
                }
            }
        }
        // A run hash is supplied only by the owning extension; no session-wide or ambient trace.
        current.extensionSpan(name, safe);
    }

    private void usage(final State current, final Usage usage, final Map<String, Object> labels) {
        current.metrics.counter(
                "yca.llm.usage.observations", 1, Map.of("kind", labels.get("kind"), "known", usage != null));
        if (usage == null) {
            return;
        }
        final var values = Map.of(
                "input",
                (long) usage.promptTokens(),
                "output",
                (long) usage.completionTokens(),
                "cache_read",
                usage.cacheReadTokens(),
                "cache_write",
                usage.cacheWriteTokens(),
                "reasoning",
                (long) usage.reasoningTokens());
        values.forEach((type, count) -> {
            if (count > 0) {
                final var attributes = new LinkedHashMap<String, Object>(labels);
                attributes.put("token.type", type);
                current.metrics.counter("yca.llm.tokens", count, attributes);
            }
        });
    }

    private String label(final String value) {
        if (value == null || !SAFE_LABEL.matcher(value).matches()) {
            return "unknown";
        }
        // Labels are bounded by aggregation, and known secret values never become dimensions.
        final var registry = redactor.registry();
        if (registry != null
                && (registry.harvestedValues().stream().anyMatch(value::contains)
                        || registry.matchers().stream().anyMatch(matcher -> matcher.matches(value))
                        || registry.matchCustomPattern(value))) {
            return "redacted";
        }
        return value;
    }

    private long now() {
        return OpenTelemetryPayloads.unixNano(clock.instant());
    }

    private Map<String, String> resourceAttributes() {
        final var result = new LinkedHashMap<String, String>();
        final var raw = configuration.resourceAttributes();
        if (raw != null && !raw.isBlank()) {
            for (final var entry : raw.split(",")) {
                final var separator = entry.indexOf('=');
                if (separator > 0 && result.size() < 64) {
                    final var key = URLDecoder.decode(
                            entry.substring(0, separator).strip().replace("+", "%2B"), StandardCharsets.UTF_8);
                    final var value = URLDecoder.decode(
                            entry.substring(separator + 1).strip().replace("+", "%2B"), StandardCharsets.UTF_8);
                    if (key.length() <= 128 && value.length() <= 1_024) {
                        result.put(key, value);
                    }
                }
            }
        }
        return result;
    }

    private void validateProcessors() {
        if (configuration.bspScheduleDelay() < 1
                || configuration.blrpScheduleDelay() < 1
                || configuration.metricExportInterval() < 1
                || configuration.bspMaxQueueSize() < 1
                || configuration.blrpMaxQueueSize() < 1
                || configuration.bspMaxExportBatchSize() < 1
                || configuration.blrpMaxExportBatchSize() < 1
                || configuration.bspMaxExportBatchSize() > configuration.bspMaxQueueSize()
                || configuration.blrpMaxExportBatchSize() > configuration.blrpMaxQueueSize()) {
            throw new IllegalArgumentException("Invalid telemetry processor bounds");
        }
    }

    private final class State {
        private final OpenTelemetryClient client;
        private final OpenTelemetryPayloads payloads;
        private final OpenTelemetryMetrics metrics;
        private final ScheduledThreadPoolExecutor scheduler;
        private final Batch traces;
        private final Batch logBatch;
        private final OpenTelemetryLogHandler logs;
        private final ReentrantLock lock = new ReentrantLock();
        private final Map<String, Span> spans = new LinkedHashMap<>();
        private final Map<String, Span> workerSessions = new LinkedHashMap<>();
        private long shells;

        private State(final OpenTelemetryClient client, final OpenTelemetryPayloads payloads, final long now) {
            this.client = client;
            this.payloads = payloads;
            metrics = new OpenTelemetryMetrics(now, 64);
            scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
                final var thread = new Thread(runnable, "yca-otel-processors");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.setRemoveOnCancelPolicy(true);
            scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            traces = new Batch(
                    OpenTelemetryClient.Signal.TRACES,
                    configuration.bspMaxQueueSize(),
                    configuration.bspMaxExportBatchSize(),
                    payloads::traces);
            logBatch = new Batch(
                    OpenTelemetryClient.Signal.LOGS,
                    configuration.blrpMaxQueueSize(),
                    configuration.blrpMaxExportBatchSize(),
                    payloads::logs);
            logs = new OpenTelemetryLogHandler(redactor, vault, clock, logBatch::offer, this::logContext);
        }

        private void start() {
            scheduler.scheduleWithFixedDelay(
                    traces::flush,
                    configuration.bspScheduleDelay(),
                    configuration.bspScheduleDelay(),
                    TimeUnit.MILLISECONDS);
            scheduler.scheduleWithFixedDelay(
                    logBatch::flush,
                    configuration.blrpScheduleDelay(),
                    configuration.blrpScheduleDelay(),
                    TimeUnit.MILLISECONDS);
            scheduler.scheduleWithFixedDelay(
                    this::snapshot,
                    configuration.metricExportInterval(),
                    configuration.metricExportInterval(),
                    TimeUnit.MILLISECONDS);
        }

        private void snapshot() {
            final var health = diagnostics();
            metrics.cumulativeCounter(
                    "yca.telemetry.processor.dropped",
                    health.traceLockDrops(),
                    Map.of("signal", "traces", "reason", "lock"));
            metrics.cumulativeCounter(
                    "yca.telemetry.processor.dropped",
                    health.traceFullDrops(),
                    Map.of("signal", "traces", "reason", "full"));
            metrics.cumulativeCounter(
                    "yca.telemetry.processor.dropped",
                    health.logLockDrops(),
                    Map.of("signal", "logs", "reason", "lock"));
            metrics.cumulativeCounter(
                    "yca.telemetry.processor.dropped",
                    health.logFullDrops(),
                    Map.of("signal", "logs", "reason", "full"));
            final var clientHealth = health.client();
            final var totals = Map.of(
                    "accepted",
                    clientHealth.accepted(),
                    "rejected",
                    clientHealth.rejected(),
                    "exported",
                    clientHealth.exported(),
                    "failed",
                    clientHealth.failed(),
                    "retries",
                    clientHealth.retries(),
                    "rejected_spans",
                    clientHealth.rejectedSpans(),
                    "rejected_logs",
                    clientHealth.rejectedLogs(),
                    "rejected_metrics",
                    clientHealth.rejectedMetrics(),
                    "invalid_responses",
                    clientHealth.invalidResponses());
            totals.forEach((outcome, count) ->
                    metrics.cumulativeCounter("yca.telemetry.export", count, Map.of("outcome", outcome)));
            // Bound each envelope independently; one high-cardinality instrument must not make
            // the entire process snapshot exceed the transport's payload reservation limit.
            for (final var metric : metrics.snapshot(now())) {
                client.offer(OpenTelemetryClient.Signal.METRICS, payloads.metrics(List.of(metric)));
            }
        }

        private Diagnostics diagnostics() {
            return new Diagnostics(
                    traces.lockDrops.sum(),
                    traces.fullDrops.sum(),
                    logBatch.lockDrops.sum(),
                    logBatch.fullDrops.sum(),
                    client.diagnostics());
        }

        private Map<String, String> logContext(final String session) {
            // SessionAwareLogRecord has no child/turn identity today. An ambiguous session is
            // deliberately uncorrelated rather than attributing a child's log to the foreground.
            if (!lock.tryLock()) {
                return Map.of();
            }
            try {
                expire();
                Span found = null;
                for (final var entry : spans.entrySet()) {
                    if (entry.getKey().startsWith("turn:") && session.equals(entry.getValue().session)) {
                        if (found != null) {
                            return Map.of();
                        }
                        found = entry.getValue();
                    }
                }
                return found == null ? Map.of() : Map.of("traceId", found.traceId, "spanId", found.spanId);
            } finally {
                lock.unlock();
            }
        }

        private void expire() {
            final var cutoff = now() - MAX_SPAN_AGE_NANOS;
            spans.values().removeIf(span -> span.started < cutoff);
            workerSessions.values().removeIf(span -> span.started < cutoff);
        }

        private void shells(final int delta) {
            lock.lock();
            try {
                shells = Math.max(0, shells + delta);
                metrics.gauge("yca.shells.active", shells);
            } finally {
                lock.unlock();
            }
        }

        private void begin(
                final String key,
                final String session,
                final String subagent,
                final String parentKey,
                final long occurredAt) {
            if (key.length() > 768
                    || (session != null && session.length() > 256)
                    || (subagent != null && subagent.length() > 256)) {
                return;
            }
            lock.lock();
            try {
                expire();
                if (spans.size() >= MAX_ACTIVE_SPANS) {
                    metrics.counter("yca.telemetry.spans.dropped", 1, Map.of());
                    return;
                }
                var parent = key.startsWith("turn:") && subagent == null
                        ? null
                        : parentKey == null ? turn(session, subagent) : spans.get(parentKey);
                if (parent == null) {
                    parent = workerParent(session);
                }
                spans.putIfAbsent(
                        key,
                        new Span(
                                parent == null ? traceId() : parent.traceId,
                                spanId(),
                                parent == null ? null : parent.spanId,
                                occurredAt,
                                session,
                                subagent));
            } finally {
                lock.unlock();
            }
        }

        private Span turn(final String session, final String subagent) {
            if (session == null) {
                return null;
            }
            Span parent = null;
            for (final var entry : spans.entrySet()) {
                final var span = entry.getValue();
                if (entry.getKey().startsWith("turn:") && session.equals(span.session)) {
                    if (Objects.equals(subagent, span.subagent)) {
                        return span;
                    }
                    if (span.subagent == null) {
                        parent = span;
                    }
                }
            }
            return parent;
        }

        private void finish(
                final String key,
                final String name,
                final long durationNanos,
                final boolean failed,
                final Map<String, ?> attributes) {
            final Span span;
            lock.lock();
            try {
                span = spans.remove(key);
            } finally {
                lock.unlock();
            }
            if (span != null) {
                final var end = durationNanos >= 0 && durationNanos <= Long.MAX_VALUE - span.started
                        ? span.started + durationNanos
                        : Math.max(span.started, now());
                exportSpan(span, name, end, failed, attributes);
            }
        }

        private void instantSpan(
                final String name,
                final String session,
                final String subagent,
                final long durationMs,
                final Map<String, ?> attributes) {
            final var end = now();
            final var duration = Math.min(Math.max(0, durationMs), MAX_SPAN_DURATION_MILLIS) * 1_000_000;
            final Span span;
            lock.lock();
            try {
                expire();
                var parent = turn(session, subagent);
                if (parent == null) {
                    parent = workerParent(session);
                }
                span = new Span(
                        parent == null ? traceId() : parent.traceId,
                        spanId(),
                        parent == null ? null : parent.spanId,
                        Math.max(0, end - duration),
                        session,
                        subagent);
            } finally {
                lock.unlock();
            }
            exportSpan(span, name, end, false, attributes);
        }

        private void extensionSpan(final String name, final Map<String, Object> attributes) {
            final var runHash = attributes.get("bestie.run.id");
            final var timestamp = now();
            final var trace = runHash instanceof String hash ? hash.substring(0, 32) : traceId();
            final var span = new Span(trace, spanId(), null, timestamp, null, null);
            if ("bestie.worker.session".equals(name)
                    && runHash instanceof String
                    && attributes.get("session.id") instanceof String session
                    && ("CREATED".equals(attributes.get("bestie.worker.state"))
                            || "OPENED".equals(attributes.get("bestie.worker.state")))) {
                lock.lock();
                try {
                    expire();
                    if (workerSessions.size() < MAX_ACTIVE_SPANS) {
                        workerSessions.putIfAbsent(session, span);
                    } else {
                        metrics.counter("yca.telemetry.spans.dropped", 1, Map.of());
                    }
                } finally {
                    lock.unlock();
                }
            }
            exportSpan(span, name, timestamp, false, attributes);
        }

        // Called only under lock. Ordinary sessions never acquire an ambient run trace.
        private Span workerParent(final String session) {
            return workerSessions.isEmpty() || session == null
                    ? null
                    : workerSessions.get(OpenTelemetryPayloads.identityHash(session));
        }

        private void exportSpan(
                final Span span,
                final String name,
                final long end,
                final boolean failed,
                final Map<String, ?> attributes) {
            final var value = new LinkedHashMap<String, Object>();
            value.put("traceId", span.traceId);
            value.put("spanId", span.spanId);
            if (span.parent != null) {
                value.put("parentSpanId", span.parent);
            }
            value.put("name", name);
            value.put("kind", "provider.request".equals(name) ? 3 : 1);
            value.put("startTimeUnixNano", Long.toString(span.started));
            value.put("endTimeUnixNano", Long.toString(end));
            value.put("status", Map.of("code", failed ? 2 : 1));
            // Session identities are trace-only, never metric labels. No paths or user-visible names.
            final var selected = new LinkedHashMap<String, Object>(attributes);
            if (span.session != null && span.session.length() <= 256) {
                selected.put("session.id", OpenTelemetryPayloads.identityHash(span.session));
            }
            if (span.subagent != null && span.subagent.length() <= 128) {
                selected.put("subagent.id", OpenTelemetryPayloads.identityHash(span.subagent));
            }
            value.put("attributes", OpenTelemetryPayloads.attributes(selected));
            traces.offer(Map.copyOf(value));
        }

        private void removeSession(final String session) {
            lock.lock();
            try {
                spans.values().removeIf(span -> Objects.equals(span.session, session));
                if (!workerSessions.isEmpty() && session != null) {
                    workerSessions.remove(OpenTelemetryPayloads.identityHash(session));
                }
            } finally {
                lock.unlock();
            }
        }

        private void close() {
            scheduler.shutdownNow();
            traces.flush();
            logBatch.flush();
            snapshot();
            client.close();
            lock.lock();
            try {
                spans.clear();
                workerSessions.clear();
            } finally {
                lock.unlock();
            }
        }

        private final class Batch {
            private final ReentrantLock queueLock = new ReentrantLock();
            private final ArrayDeque<Map<String, Object>> queue = new ArrayDeque<>();
            private final OpenTelemetryClient.Signal signal;
            private final int capacity;
            private final int batchSize;
            private final Function<List<Map<String, Object>>, Map<String, Object>> envelope;
            private final AtomicBoolean scheduled = new AtomicBoolean();
            private final LongAdder lockDrops = new LongAdder();
            private final LongAdder fullDrops = new LongAdder();

            private Batch(
                    final OpenTelemetryClient.Signal signal,
                    final int capacity,
                    final int batchSize,
                    final Function<List<Map<String, Object>>, Map<String, Object>> envelope) {
                this.signal = signal;
                this.capacity = Math.min(capacity, 65_536);
                this.batchSize = Math.min(batchSize, this.capacity);
                this.envelope = envelope;
            }

            private void offer(final Map<String, Object> item) {
                if (!queueLock.tryLock()) {
                    lockDrops.increment();
                    return;
                }
                try {
                    if (queue.size() >= capacity) {
                        fullDrops.increment();
                        return;
                    }
                    queue.addLast(item);
                    if (queue.size() >= batchSize && scheduled.compareAndSet(false, true)) {
                        try {
                            scheduler.execute(() -> {
                                try {
                                    flush();
                                } finally {
                                    scheduled.set(false);
                                }
                            });
                        } catch (final RejectedExecutionException ignored) {
                            scheduled.set(false);
                        }
                    }
                } finally {
                    queueLock.unlock();
                }
            }

            private void flush() {
                for (var remaining = capacity; remaining > 0; remaining -= batchSize) {
                    final var batch = new ArrayList<Map<String, Object>>(batchSize);
                    queueLock.lock();
                    try {
                        while (!queue.isEmpty() && batch.size() < batchSize) {
                            batch.add(queue.removeFirst());
                        }
                    } finally {
                        queueLock.unlock();
                    }
                    if (batch.isEmpty()) {
                        return;
                    }
                    client.offer(signal, envelope.apply(batch));
                }
            }
        }
    }

    private static String traceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String spanId() {
        return traceId().substring(0, 16);
    }

    private record Span(String traceId, String spanId, String parent, long started, String session, String subagent) {}
}
