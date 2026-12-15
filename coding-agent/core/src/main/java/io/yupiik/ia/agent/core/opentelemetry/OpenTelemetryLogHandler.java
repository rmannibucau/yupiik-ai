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

import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.wiring.SessionAwareLogRecord;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Freezes JUL records into content-restricted, redacted OTLP values before asynchronous export. */
public final class OpenTelemetryLogHandler extends Handler implements AutoCloseable {
    private static final Pattern TRACE_ID = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern SPAN_ID = Pattern.compile("[a-f0-9]{16}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/=:@-]{4,}");
    private static final Pattern PEM =
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)(authorization|password|passwd|api[_-]?key|access[_-]?token|secret)(\\s*[:=]\\s*)(?:(?:Bearer|Basic)\\s+)?[^\\s,;]+");
    private static final Pattern CONTENT =
            Pattern.compile("(?i)ToolDiagnostic|\\bprompt\\b|(?:tool.arguments|assistant.content)\\s*[:=]");
    private final ThreadLocal<Boolean> publishing = ThreadLocal.withInitial(() -> false);
    private final SecretRedactor redactor;
    private final SecretVault vault;
    private final Clock clock;
    private final Consumer<Map<String, Object>> sink;
    private final Function<String, Map<String, String>> correlation;
    private static final Formatter MESSAGE_FORMATTER = new Formatter() {
        @Override
        public String format(final LogRecord record) {
            return formatMessage(record);
        }
    };
    private volatile boolean closed;

    public OpenTelemetryLogHandler(
            final SecretRedactor redactor,
            final SecretVault vault,
            final Clock clock,
            final Consumer<Map<String, Object>> sink,
            final Function<String, Map<String, String>> correlation) {
        this.redactor = redactor;
        this.vault = vault;
        this.clock = clock;
        this.sink = sink;
        this.correlation = correlation;
        setLevel(Level.INFO);
    }

    @Override
    public void publish(final LogRecord record) {
        if (closed || record == null || !isLoggable(record) || publishing.get()) {
            return;
        }
        final var logger = record.getLoggerName();
        if (logger != null
                && (logger.startsWith("io.yupiik.ia.agent.core.opentelemetry")
                        || logger.startsWith("io.yupiik.fusion.httpclient")
                        || logger.startsWith("java.net.http")
                        || logger.startsWith("jdk.httpclient"))) {
            return;
        }
        publishing.set(true);
        try {
            final var session = record instanceof SessionAwareLogRecord aware ? aware.sessionId() : null;
            final var context = session != null && session.length() <= 256 ? correlation.apply(session) : null;
            final var trace = context == null ? null : context.get("traceId");
            final var span = context == null ? null : context.get("spanId");
            // Only immutable, bounded scalar parameters enter JUL's MessageFormat semantics.
            // The record, arbitrary objects and Throwable messages never reach the async sink.
            final var body = message(record);
            final var safeBody = body == null
                    ? ""
                    : body.length() > 16_384 || CONTENT.matcher(body).find()
                            ? "[content omitted]"
                            : sanitize(body, session);
            final var attributes = new LinkedHashMap<String, Object>();
            if (logger != null) {
                attributes.put("log.logger", sanitize(logger, session));
            }
            if (session != null && session.length() <= 256) {
                attributes.put("session.id", OpenTelemetryPayloads.identityHash(session));
            }
            if (record.getThrown() != null) {
                attributes.put("exception.type", record.getThrown().getClass().getName());
            }
            final var severity = record.getLevel().intValue();
            final var frozen = new LinkedHashMap<String, Object>(Map.<String, Object>of(
                    "timeUnixNano", Long.toString(OpenTelemetryPayloads.unixNano(record.getInstant())),
                    "observedTimeUnixNano", Long.toString(OpenTelemetryPayloads.unixNano(clock.instant())),
                    "severityNumber",
                            severity >= Level.SEVERE.intValue() ? 17 : severity >= Level.WARNING.intValue() ? 13 : 9,
                    "severityText",
                            severity >= Level.SEVERE.intValue()
                                    ? "ERROR"
                                    : severity >= Level.WARNING.intValue() ? "WARN" : "INFO",
                    "body", Map.of("stringValue", safeBody),
                    "attributes", OpenTelemetryPayloads.attributes(attributes)));
            if (trace != null
                    && span != null
                    && TRACE_ID.matcher(trace).matches()
                    && SPAN_ID.matcher(span).matches()
                    && !"0".repeat(32).equals(trace)
                    && !"0".repeat(16).equals(span)) {
                frozen.put("traceId", trace);
                frozen.put("spanId", span);
            }
            sink.accept(Map.copyOf(frozen));
        } catch (final RuntimeException ignored) {
            // Fail closed without reporting through JUL (which would recurse into this handler).
        } finally {
            publishing.remove();
        }
    }

    private String message(final LogRecord record) {
        final var template = record.getMessage();
        if (template == null) {
            return "";
        }
        if (template.length() > 2_048) {
            return "[content omitted]";
        }
        final var parameters = record.getParameters();
        if (parameters == null || parameters.length == 0) {
            return template;
        }
        if (parameters.length > 16) {
            return "[content omitted]";
        }
        final var safe = new Object[parameters.length];
        for (var i = 0; i < safe.length; i++) {
            final var parameter = parameters[i];
            if (parameter == null
                    || parameter instanceof Boolean
                    || parameter instanceof Character
                    || parameter instanceof Byte
                    || parameter instanceof Short
                    || parameter instanceof Integer
                    || parameter instanceof Long
                    || parameter instanceof Float
                    || parameter instanceof Double) {
                safe[i] = parameter;
            } else if (parameter instanceof String text && text.length() <= 1_024) {
                safe[i] = text;
            } else {
                safe[i] = "[parameter omitted]";
            }
        }
        final var copy = new LogRecord(record.getLevel(), template);
        copy.setParameters(safe);
        // No arbitrary ResourceBundle callbacks: the application's frozen template is the boundary.
        return MESSAGE_FORMATTER.formatMessage(copy);
    }

    private String sanitize(final String text, final String session) {
        var result = session != null && session.length() <= 256
                ? text.replace(session, OpenTelemetryPayloads.identityHash(session))
                : text;
        final var registry = redactor.registry();
        // Telemetry redaction must not be disabled by the LLM's per-session PASSTHROUGH mode.
        if (registry != null) {
            for (final var secret : registry.harvestedValues()) {
                if (!secret.isEmpty()) {
                    result = result.replace(secret, "[REDACTED]");
                }
            }
            for (final var pattern : registry.customPatterns()) {
                result = pattern.matcher(result).replaceAll("[REDACTED]");
            }
            final var matcher = TOKEN.matcher(result);
            final var out = new StringBuilder();
            while (matcher.find()) {
                final var token = matcher.group();
                final var secret = registry.matchers().stream().anyMatch(candidate -> candidate.matches(token));
                matcher.appendReplacement(out, secret ? "[REDACTED]" : Matcher.quoteReplacement(token));
            }
            matcher.appendTail(out);
            result = out.toString();
        }
        final var secrets = new ArrayList<String>();
        vault.forEachFake(session, (fake, real) -> secrets.add(real));
        secrets.sort(Comparator.comparingInt(String::length).reversed());
        for (final var secret : secrets) {
            if (!secret.isEmpty()) {
                result = result.replace(secret, "[REDACTED]");
            }
        }
        result = PEM.matcher(result).replaceAll("[REDACTED]");
        result = CREDENTIAL.matcher(result).replaceAll("$1$2[REDACTED]");
        result = result.replace('\r', ' ').replace('\n', ' ');
        return result.length() > 8_192 ? result.substring(0, 8_192) : result;
    }

    @Override
    public void flush() {
        // The bounded exporter owns flushing and its shutdown deadline.
    }

    @Override
    public void close() {
        closed = true;
    }
}
