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

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.json.JsonOthers;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.OpenTelemetryConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProtocolException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLException;

/**
 * Bounded OTLP/HTTP JSON exporter. The mapper and HTTP client are borrowed, never closed.
 * No logging is performed: diagnostics contain counters only, preventing telemetry recursion and secret leakage.
 * This client transports complete envelopes; processors own batching and metric aggregation.
 */
public final class OpenTelemetryClient implements AutoCloseable {
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final Duration MAX_LIFETIME = Duration.ofDays(1);
    private static final long MAX_LIFETIME_MILLIS = MAX_LIFETIME.toMillis();
    private static final long MAX_LIFETIME_NANOS = MAX_LIFETIME.toNanos();
    private static final Pattern HEADER_SEPARATOR = Pattern.compile(",");

    public enum Signal {
        TRACES,
        LOGS,
        METRICS
    }

    /** Explicit Object-valued serialization avoids runtime generic-map codec inference/cache collisions. */
    @JsonModel
    public record Envelope(@JsonOthers Map<String, Object> values) {}

    /** No endpoints, headers, payloads, response bodies or exception messages are exposed. */
    public record Diagnostics(
            long accepted,
            long rejected,
            long exported,
            long failed,
            long retries,
            long rejectedSpans,
            long rejectedLogs,
            long rejectedMetrics,
            long invalidResponses,
            String lastFailureType) {}

    private final OpenTelemetryConfiguration config;
    private final JsonMapper mapper;
    private final HttpClient http;
    private final EnumMap<Signal, Channel> channels = new EnumMap<>(Signal.class);
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition drained = lock.newCondition();
    private final Set<Entry> retained = new HashSet<>();
    private final ScheduledThreadPoolExecutor worker;
    private final LongAdder accepted = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder exported = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder retries = new LongAdder();
    private final LongAdder rejectedSpans = new LongAdder();
    private final LongAdder rejectedLogs = new LongAdder();
    private final LongAdder rejectedMetrics = new LongAdder();
    private final LongAdder invalidResponses = new LongAdder();
    private volatile String lastFailureType;
    private ScheduledFuture<?> wake;
    private long wakeAt;
    private int inflight;
    private int cursor;
    private boolean accepting = true;
    private boolean stopped;

    public OpenTelemetryClient(
            final OpenTelemetryConfiguration config, final JsonMapper mapper, final HttpClient http) {
        this.config = Objects.requireNonNull(config);
        this.mapper = Objects.requireNonNull(mapper);
        this.http = Objects.requireNonNull(http);
        validate();
        channels.put(
                Signal.TRACES,
                channel(
                        Signal.TRACES,
                        config.tracesEndpoint(),
                        config.tracesHeaders(),
                        config.tracesTimeout(),
                        config.tracesProtocol(),
                        config.tracesCompression(),
                        config.bspExportTimeout()));
        channels.put(
                Signal.LOGS,
                channel(
                        Signal.LOGS,
                        config.logsEndpoint(),
                        config.logsHeaders(),
                        config.logsTimeout(),
                        config.logsProtocol(),
                        config.logsCompression(),
                        config.blrpExportTimeout()));
        channels.put(
                Signal.METRICS,
                channel(
                        Signal.METRICS,
                        config.metricsEndpoint(),
                        config.metricsHeaders(),
                        config.metricsTimeout(),
                        config.metricsProtocol(),
                        config.metricsCompression(),
                        config.metricExportTimeout()));
        worker = new ScheduledThreadPoolExecutor(1, runnable -> {
            final var thread = new Thread(runnable, "yca-otlp");
            thread.setDaemon(true);
            return thread;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    /**
     * Never waits for network, serialization or queue capacity. Returns false on disabled/full/invalid/closed.
     * Like JDK nonblocking queue offers, only bounded state transitions use a short mutex.
     * Takes a bounded defensive snapshot of JSON maps/lists/scalars on the caller thread (maximum depth 32).
     * The conservative byte reservation counts each UTF-16 code unit as six JSON bytes and bounds traversal too.
     */
    public boolean offer(final Signal signal, final Map<String, Object> envelope) {
        if (config.sdkDisabled() || signal == null || envelope == null) {
            rejected.increment();
            return false;
        }
        final Snapshot snapshot;
        try {
            final var budget = new Budget(config.maxPayloadBytes());
            snapshot = new Snapshot(copy(envelope, budget, 0), budget.used);
        } catch (final RuntimeException invalid) {
            rejected.increment();
            return false;
        }
        lock.lock();
        try {
            final var channel = channels.get(signal);
            if (!accepting
                    || channel.items >= config.queueItems()
                    || snapshot.bytes > config.queueBytes() - channel.bytes) {
                rejected.increment();
                return false;
            }
            final var entry = new Entry(channel, snapshot, System.nanoTime(), channel.timeout);
            channel.items++;
            channel.bytes += snapshot.bytes;
            channel.pending.addLast(entry);
            retained.add(entry);
            accepted.increment();
            schedule(System.nanoTime());
            return true;
        } finally {
            lock.unlock();
        }
    }

    public Diagnostics diagnostics() {
        return new Diagnostics(
                accepted.sum(),
                rejected.sum(),
                exported.sum(),
                failed.sum(),
                retries.sum(),
                rejectedSpans.sum(),
                rejectedLogs.sum(),
                rejectedMetrics.sum(),
                invalidResponses.sum(),
                lastFailureType);
    }

    /** Waits at most timeout for all retained envelopes, without disabling subsequent offers. */
    public boolean flush(final Duration timeout) {
        Objects.requireNonNull(timeout);
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Negative OTLP flush timeout");
        }
        final long deadline = System.nanoTime() + boundedNanos(timeout);
        try {
            if (!lock.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                return false;
            }
            try {
                while (!retained.isEmpty()) {
                    final long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    drained.awaitNanos(remaining);
                }
                return true;
            } finally {
                lock.unlock();
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Stops admission, flushes for closeTimeout, then cancels remaining requests. Never closes the HTTP client. */
    @Override
    public void close() {
        lock.lock();
        try {
            accepting = false;
        } finally {
            lock.unlock();
        }
        flush(Duration.ofMillis(config.closeTimeout()));
        lock.lock();
        try {
            stopped = true;
            if (wake != null) {
                wake.cancel(false);
            }
            for (final var entry : List.copyOf(retained)) {
                finish(entry, false);
            }
        } finally {
            lock.unlock();
        }
        worker.shutdownNow();
    }

    private void validate() {
        if (!"http/json".equals(config.protocol())) {
            throw new IllegalArgumentException("OTLP supports only http/json");
        }
        if (!"gzip".equals(config.compression()) && !"none".equals(config.compression())) {
            throw new IllegalArgumentException("OTLP compression must be gzip or none");
        }
        if (config.queueItems() < 1
                || config.queueBytes() < 1
                || config.maxPayloadBytes() < 1
                || config.maxInflight() < 1
                || config.maxAttempts() < 1
                || config.timeout() < 1
                || config.exportDeadline() < 1
                || config.closeTimeout() < 0
                || config.retryInitialDelay() < 1
                || config.retryMaxDelay() < config.retryInitialDelay()
                || config.bspExportTimeout() < 1
                || config.blrpExportTimeout() < 1
                || config.metricExportTimeout() < 1
                || config.tracesTimeout() < 0
                || config.logsTimeout() < 0
                || config.metricsTimeout() < 0
                || config.exportDeadline() > MAX_LIFETIME_MILLIS
                || config.retryMaxDelay() > MAX_LIFETIME_MILLIS
                || config.closeTimeout() > MAX_LIFETIME_MILLIS) {
            throw new IllegalArgumentException("Invalid OTLP transport bounds");
        }
    }

    private Channel channel(
            final Signal signal,
            final String endpoint,
            final String headers,
            final long timeout,
            final String protocol,
            final String compression,
            final long processorTimeout) {
        if (protocol != null && !"http/json".equals(protocol)) {
            throw new IllegalArgumentException("Unsupported OTLP signal protocol");
        }
        final var encoding = compression == null ? config.compression() : compression;
        if (!"gzip".equals(encoding) && !"none".equals(encoding)) {
            throw new IllegalArgumentException("Unsupported OTLP signal compression");
        }
        try {
            final var base = config.endpoint();
            final var uri = URI.create(
                    endpoint != null
                            ? endpoint
                            : (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/v1/"
                                    + signal.name().toLowerCase(Locale.ROOT));
            if ((!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || uri.getRawQuery() != null) {
                throw new IllegalArgumentException();
            }
            final var parsed = new LinkedHashMap<String, String>();
            final var raw = headers != null ? headers : config.headers();
            if (raw != null && !raw.isBlank()) {
                for (final var part : HEADER_SEPARATOR.split(raw)) {
                    final int equals = part.indexOf('=');
                    if (equals < 1) {
                        throw new IllegalArgumentException();
                    }
                    final var key = decode(part.substring(0, equals).strip());
                    final var value = decode(part.substring(equals + 1).strip());
                    if (Set.of(
                                    "content-type",
                                    "content-encoding",
                                    "content-length",
                                    "host",
                                    "connection",
                                    "expect",
                                    "upgrade")
                            .contains(key.toLowerCase(Locale.ROOT))) {
                        throw new IllegalArgumentException();
                    }
                    // Let the JDK validate header tokens and CR/LF, without including secrets in diagnostics.
                    HttpRequest.newBuilder(uri).header(key, value);
                    parsed.put(key, value);
                }
            }
            return new Channel(
                    signal,
                    uri,
                    Map.copyOf(parsed),
                    Math.min(
                            config.exportDeadline(),
                            Math.min(processorTimeout, timeout == 0 ? config.timeout() : timeout)),
                    encoding);
        } catch (final RuntimeException invalid) {
            // Do not retain an exception cause that could contain credentials or an endpoint.
            throw new IllegalArgumentException("Invalid OTLP endpoint or headers");
        }
    }

    private String decode(final String value) {
        // OTEL uses percent encoding, not HTML form encoding: literal '+' must survive.
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    // All scheduler state and completion transitions are protected by lock. Only one pump is scheduled.
    private void schedule(final long when) {
        if (stopped || (wake != null && !wake.isDone() && wakeAt <= when)) {
            return;
        }
        if (wake != null) {
            wake.cancel(false);
        }
        wakeAt = when;
        wake = worker.schedule(this::pump, Math.max(0, when - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    private void pump() {
        // Completions occupy their retained entry, not an unbounded executor task queue.
        final List<Entry> completions;
        lock.lock();
        try {
            wake = null;
            completions = retained.stream().filter(e -> e.completed).toList();
        } finally {
            lock.unlock();
        }
        for (final var entry : completions) {
            completed(entry, entry.response, entry.error);
        }
        lock.lock();
        try {
            if (stopped) {
                return;
            }
            final long now = System.nanoTime();
            for (final var entry : List.copyOf(retained)) {
                if (now - entry.deadline >= 0) {
                    finish(entry, false);
                }
            }
        } finally {
            lock.unlock();
        }
        while (true) {
            final Entry entry;
            lock.lock();
            try {
                entry = inflight < config.maxInflight() && !stopped ? next() : null;
                if (entry == null) {
                    long earliest = Long.MAX_VALUE;
                    final long now = System.nanoTime();
                    for (final var pending : retained) {
                        earliest = Math.min(earliest, pending.deadline);
                        if (!pending.sending && inflight < config.maxInflight()) {
                            earliest = Math.min(earliest, Math.max(now, pending.ready));
                        }
                    }
                    if (earliest != Long.MAX_VALUE) {
                        schedule(earliest);
                    }
                    return;
                }
                entry.sending = true;
                inflight++;
                entry.attempts++;
            } finally {
                lock.unlock();
            }
            send(entry);
        }
    }

    private Entry next() {
        final var signals = Signal.values();
        final long now = System.nanoTime();
        for (int i = 0; i < signals.length; i++) {
            final int index = (cursor + i) % signals.length;
            final var pending = channels.get(signals[index]).pending;
            final var iterator = pending.iterator();
            while (iterator.hasNext()) {
                final var entry = iterator.next();
                if (now - entry.ready >= 0) {
                    iterator.remove();
                    cursor = (index + 1) % signals.length;
                    return entry;
                }
            }
        }
        return null;
    }

    private void send(final Entry entry) {
        try {
            // Serialization and compression only run on the bounded single worker, never on offer/callback threads.
            if (entry.body == null) {
                @SuppressWarnings("unchecked")
                final var values = (Map<String, Object>) entry.snapshot.value;
                final var json = mapper.toBytes(new Envelope(values));
                if (json.length > config.maxPayloadBytes()) {
                    throw new IllegalArgumentException("Oversize OTLP envelope");
                }
                if ("gzip".equals(entry.channel.compression)) {
                    final var output = new ByteArrayOutputStream();
                    try (final var gzip = new GZIPOutputStream(output)) {
                        gzip.write(json);
                    }
                    entry.body = output.toByteArray();
                } else {
                    entry.body = json;
                }
            }
            final HttpRequest request;
            lock.lock();
            try {
                if (!retained.contains(entry)) {
                    return;
                }
                final long remaining = entry.deadline - System.nanoTime();
                if (remaining <= 0 || stopped) {
                    finish(entry, false);
                    return;
                }
                final var builder = HttpRequest.newBuilder(entry.channel.uri)
                        .timeout(Duration.ofNanos(
                                Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(entry.channel.timeout))))
                        .header("Content-Type", "application/json");
                if ("gzip".equals(entry.channel.compression)) {
                    builder.header("Content-Encoding", "gzip");
                }
                entry.channel.headers.forEach(builder::header);
                request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(entry.body))
                        .build();
            } finally {
                lock.unlock();
            }
            // The borrowed transport can run interceptors synchronously; never invoke it under the state mutex.
            final var future = http.sendAsync(request, info -> new BoundedResponseSubscriber());
            lock.lock();
            try {
                if (!retained.contains(entry)) {
                    future.cancel(true);
                    return;
                }
                entry.future = future;
            } finally {
                lock.unlock();
            }
            future.whenComplete((response, error) -> {
                lock.lock();
                try {
                    if (retained.contains(entry)) {
                        entry.response = response;
                        entry.error = error;
                        entry.completed = true;
                        schedule(System.nanoTime());
                    }
                } finally {
                    lock.unlock();
                }
            });
        } catch (final RuntimeException | IOException error) {
            final var frames = error.getStackTrace();
            lastFailureType = error.getClass().getName()
                    + (frames.length == 0 ? "" : "@" + frames[0].getClassName() + "." + frames[0].getMethodName());
            // Serialization/configuration/compression errors are permanent, not network failures.
            lock.lock();
            try {
                finish(entry, false);
            } finally {
                lock.unlock();
            }
        }
    }

    private void completed(final Entry entry, final HttpResponse<byte[]> response, final Throwable error) {
        // Parsing is bounded and performed only by the single worker, outside the admission mutex.
        final long rejectionCount =
                error == null && response != null && response.statusCode() >= 200 && response.statusCode() < 300
                        ? rejectionCount(entry.channel.signal, response.body())
                        : 0;
        final boolean oversized = responseTooLarge(error);
        lock.lock();
        try {
            if (!retained.contains(entry)) {
                return;
            }
            if (System.nanoTime() - entry.deadline >= 0) {
                finish(entry, false);
                return;
            }
            entry.completed = false;
            entry.response = null;
            entry.error = null;
            entry.future = null;
            final int status = response == null ? 0 : response.statusCode();
            if (oversized) {
                invalidResponses.increment();
            }
            if (error == null && status >= 200 && status < 300) {
                if (rejectionCount < 0) {
                    invalidResponses.increment();
                } else {
                    switch (entry.channel.signal) {
                        case TRACES -> rejectedSpans.add(rejectionCount);
                        case LOGS -> rejectedLogs.add(rejectionCount);
                        case METRICS -> rejectedMetrics.add(rejectionCount);
                    }
                }
                // Partial success and malformed success bodies are both terminal, never retried.
                finish(entry, rejectionCount == 0);
            } else if (!oversized
                    && entry.attempts < config.maxAttempts()
                    && (error != null
                            ? transientNetwork(error)
                            : status == 429 || status == 502 || status == 503 || status == 504)) {
                final long delay = retryDelay(entry, response);
                final long now = System.nanoTime();
                if (delay < entry.deadline - now) {
                    entry.sending = false;
                    inflight--;
                    entry.ready = now + delay;
                    entry.channel.pending.addLast(entry);
                    retries.increment();
                } else {
                    finish(entry, false);
                }
            } else {
                finish(entry, false);
            }
            schedule(System.nanoTime());
        } finally {
            lock.unlock();
        }
    }

    private boolean responseTooLarge(final Throwable error) {
        Throwable cause = error;
        // HTTP implementations can wrap subscriber failures as IOException/CompletionException.
        for (int i = 0; cause != null && i < 16; i++) {
            if (cause instanceof ResponseTooLargeException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private boolean transientNetwork(final Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause instanceof IOException
                && !(cause instanceof SSLException)
                && !(cause instanceof ProtocolException);
    }

    private long rejectionCount(final Signal signal, final byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_RESPONSE_BYTES) {
            return -1;
        }
        try {
            final var json = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(body))
                    .toString();
            // Bound parser nesting as well as bytes, and reject trailing values. Do not retain any body/message.
            int depth = 0;
            boolean quoted = false;
            boolean escaped = false;
            boolean ended = false;
            for (int i = 0; i < json.length(); i++) {
                final char c = json.charAt(i);
                if (ended && !Character.isWhitespace(c)) {
                    return -1;
                }
                if (quoted) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        quoted = false;
                    }
                } else if (c == '"') {
                    quoted = true;
                } else if (c == '{' || c == '[') {
                    if (++depth > 32) {
                        return -1;
                    }
                } else if (c == '}' || c == ']') {
                    if (--depth == 0) {
                        ended = true;
                    }
                }
            }
            if (depth != 0 || quoted || !ended || !(mapper.fromString(Object.class, json) instanceof Map<?, ?> root)) {
                return -1;
            }
            final var partial = root.get("partialSuccess");
            if (partial == null) {
                return 0;
            }
            if (!(partial instanceof Map<?, ?> fields)) {
                return -1;
            }
            if (fields.get("errorMessage") != null && !(fields.get("errorMessage") instanceof String)) {
                return -1;
            }
            final var key =
                    switch (signal) {
                        case TRACES -> "rejectedSpans";
                        case LOGS -> "rejectedLogRecords";
                        case METRICS -> "rejectedDataPoints";
                    };
            final var count = fields.get(key);
            if (count == null) {
                return 0;
            }
            // OTLP JSON int64 accepts quoted or unquoted decimal values, never fractions/negative counts.
            final long value = Long.parseLong(count.toString());
            return value < 0 ? -1 : value;
        } catch (final RuntimeException | CharacterCodingException invalid) {
            return -1;
        }
    }

    private static final class ResponseTooLargeException extends RuntimeException {
        private ResponseTooLargeException() {
            super("OTLP response size bound");
        }
    }

    /** Copies at most 64 KiB, requesting one HTTP buffer batch at a time. No parsing on HTTP threads. */
    private static final class BoundedResponseSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(final List<ByteBuffer> buffers) {
            if (body.isDone()) {
                return;
            }
            for (final var buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new ResponseTooLargeException());
                    return;
                }
                final var copy = new byte[buffer.remaining()];
                buffer.get(copy);
                bytes.writeBytes(copy);
            }
            subscription.request(1);
        }

        @Override
        public void onError(final Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }

    private long retryDelay(final Entry entry, final HttpResponse<byte[]> response) {
        long cap = config.retryInitialDelay();
        for (int i = 1; i < entry.attempts && cap < config.retryMaxDelay(); i++) {
            cap = Math.min(config.retryMaxDelay(), cap * 2);
        }
        long millis = ThreadLocalRandom.current().nextLong(Math.max(1, cap / 2), cap + 1);
        if (response != null) {
            final var retryAfter = response.headers().firstValue("Retry-After");
            if (retryAfter.isPresent()) {
                final var raw = retryAfter.get().strip();
                try {
                    final long seconds = Long.parseLong(raw);
                    if (seconds >= 0) {
                        millis = Math.max(millis, seconds > Long.MAX_VALUE / 1000 ? Long.MAX_VALUE : seconds * 1000);
                    }
                } catch (final NumberFormatException notSeconds) {
                    try {
                        final long date = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant()
                                .toEpochMilli();
                        millis = Math.max(millis, Math.max(0, date - System.currentTimeMillis()));
                    } catch (final DateTimeParseException invalidDate) {
                        // Invalid Retry-After uses bounded exponential jitter instead.
                    }
                }
            }
        }
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private void finish(final Entry entry, final boolean success) {
        if (!retained.remove(entry)) {
            return;
        }
        entry.channel.pending.remove(entry);
        entry.channel.items--;
        entry.channel.bytes -= entry.snapshot.bytes;
        if (entry.sending) {
            inflight--;
        }
        if (success) {
            exported.increment();
        } else {
            failed.increment();
        }
        final var future = entry.future;
        entry.future = null;
        entry.response = null;
        entry.error = null;
        if (future != null) {
            future.cancel(true);
        }
        drained.signalAll();
    }

    private long boundedNanos(final Duration timeout) {
        return timeout.compareTo(MAX_LIFETIME) > 0 ? MAX_LIFETIME_NANOS : timeout.toNanos();
    }

    private Object copy(final Object value, final Budget budget, final int depth) {
        if (depth > 32) {
            throw new IllegalArgumentException("OTLP nesting bound");
        }
        budget.add(8);
        if (value == null || value instanceof Boolean) {
            return value;
        }
        if (value instanceof String text) {
            budget.add(6L * text.length());
            return text;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            budget.add(24);
            return value;
        }
        if (value instanceof Double doubleValue && Double.isFinite(doubleValue)
                || value instanceof Float floatValue && Float.isFinite(floatValue)) {
            budget.add(32);
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            for (final var item : map.entrySet()) {
                if (!(item.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("OTLP keys must be strings");
                }
                budget.add(8L + 6L * key.length());
                result.put(key, copy(item.getValue(), budget, depth + 1));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) {
            final var result = new ArrayList<>();
            for (final var item : list) {
                result.add(copy(item, budget, depth + 1));
            }
            return Collections.unmodifiableList(result);
        }
        throw new IllegalArgumentException("Unsupported OTLP JSON value");
    }

    private record Snapshot(Object value, long bytes) {}

    private static final class Budget {
        private final long limit;
        private long used;

        private Budget(final long limit) {
            this.limit = limit;
        }

        private void add(final long bytes) {
            used += bytes;
            if (used > limit) {
                throw new IllegalArgumentException("OTLP payload bound");
            }
        }
    }

    private static final class Channel {
        private final Signal signal;
        private final String compression;
        private final URI uri;
        private final Map<String, String> headers;
        private final long timeout;
        private final ArrayDeque<Entry> pending = new ArrayDeque<>();
        private int items;
        private long bytes;

        private Channel(
                final Signal signal,
                final URI uri,
                final Map<String, String> headers,
                final long timeout,
                final String compression) {
            this.signal = signal;
            this.compression = compression;
            this.uri = uri;
            this.headers = headers;
            this.timeout = timeout;
        }
    }

    private static final class Entry {
        private final Channel channel;
        private final Snapshot snapshot;
        private final long deadline;
        private long ready;
        private boolean sending;
        private int attempts;
        private byte[] body;
        private CompletableFuture<HttpResponse<byte[]>> future;
        private HttpResponse<byte[]> response;
        private Throwable error;
        private boolean completed;

        private Entry(final Channel channel, final Snapshot snapshot, final long now, final long lifetime) {
            this.channel = channel;
            this.snapshot = snapshot;
            this.ready = now;
            this.deadline = now + TimeUnit.MILLISECONDS.toNanos(lifetime);
        }
    }
}
