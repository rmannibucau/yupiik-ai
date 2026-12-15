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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.security.WellKnownPrefixesSecretMatcher;
import io.yupiik.ia.agent.core.wiring.SessionAwareLogRecord;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

class OpenTelemetryLogHandlerTest {
    @Test
    void freezesIdentityAndMessageWithoutThrowableParametersOrPassthroughSecrets() {
        final var vault = new SecretVault();
        final var registry = new SecretRegistry(null, List.of(new WellKnownPrefixesSecretMatcher()), vault, List.of());
        registry.registerValues("harvested-password");
        vault.record("session-a", "fake", "vault-password");
        final var records = new ArrayList<Map<String, Object>>();
        final var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        final var logger = Logger.getLogger("otel.test.safe");
        final var handler = new OpenTelemetryLogHandler(
                new SecretRedactor(registry, null), vault, clock, records::add, session -> Map.of());
        try {
            final var record = SessionAwareLogRecord.of(
                    logger,
                    "session-a",
                    Level.WARNING,
                    "Failed harvested-password vault-password password=inline-value Authorization: Bearer bearer-value {0}\nnext",
                    new IllegalStateException("RAW-THROWABLE-SECRET"));
            record.setInstant(clock.instant());
            record.setParameters(new Object[] {
                new Object() {
                    @Override
                    public String toString() {
                        throw new AssertionError("Log parameters must not be evaluated");
                    }
                }
            });
            handler.publish(record);
            record.setMessage("MUTATED SECRET");
            record.setLoggerName("MUTATED LOGGER");
            assertEquals(1, records.size());
            final var frozen = records.getFirst();
            final var text = frozen.toString();
            assertFalse(text.contains("harvested-password"));
            assertFalse(text.contains("vault-password"));
            assertFalse(text.contains("0vUKW9-yBIq6"));
            assertFalse(text.contains("bearer-value"));
            assertFalse(text.contains("RAW-THROWABLE-SECRET"));
            assertFalse(text.contains("MUTATED"));
            assertTrue(text.contains("[REDACTED]"));
            assertFalse(text.contains("session-a"));
            assertTrue(text.contains(OpenTelemetryPayloads.identityHash("session-a")));
            assertTrue(text.contains("java.lang.IllegalStateException"));
            assertEquals(13, frozen.get("severityNumber"));
            assertEquals(Long.toString(OpenTelemetryPayloads.unixNano(clock.instant())), frozen.get("timeUnixNano"));
            assertFalse(frozen.containsKey("traceId"), "No ambient thread-local trace is invented for global logs");
        } finally {
            handler.close();
        }
    }

    @Test
    void contentAndExporterRecursionAreExcludedAndCloseDisablesPublishing() {
        final var vault = new SecretVault();
        final var records = new ArrayList<Map<String, Object>>();
        final var handler = new OpenTelemetryLogHandler(
                new SecretRedactor(null, null), vault, Clock.systemUTC(), records::add, session -> Map.of());
        try {
            final var internal = new LogRecord(Level.SEVERE, "transport-secret");
            internal.setLoggerName("io.yupiik.ia.agent.core.opentelemetry.OpenTelemetryClient");
            handler.publish(internal);
            internal.setLoggerName("java.net.http.HttpClient");
            handler.publish(internal);
            assertTrue(records.isEmpty());
            handler.publish(new LogRecord(Level.INFO, "ToolDiagnostic[name=read, detail=PRIVATE]"));
            handler.publish(new LogRecord(Level.INFO, "prompt: PRIVATE-PROMPT"));
            assertEquals(2, records.size());
            assertFalse(records.toString().contains("PRIVATE"));
            assertTrue(records.toString().contains("[content omitted]"));
            handler.publish(new LogRecord(Level.FINE, "not enabled"));
            assertEquals(2, records.size());
        } finally {
            handler.close();
        }
        handler.publish(new LogRecord(Level.INFO, "after close"));
        assertEquals(2, records.size());
    }

    @Test
    void sanitizerFailuresAndRecursivePublicationFailClosed() {
        final var vault = new SecretVault();
        final var records = new ArrayList<Map<String, Object>>();
        final var reference = new OpenTelemetryLogHandler[1];
        final var handler = new OpenTelemetryLogHandler(
                new SecretRedactor(null, null),
                vault,
                Clock.systemUTC(),
                value -> {
                    records.add(value);
                    reference[0].publish(new LogRecord(Level.INFO, "recursive"));
                },
                session -> Map.of());
        try {
            reference[0] = handler;
            handler.publish(new LogRecord(Level.INFO, "original"));
            assertEquals(1, records.size());
        } finally {
            handler.close();
        }
    }

    @Test
    void formatsSafeScalarsWithJulSemanticsThenRedactsAndFreezesExplicitContext() {
        final var vault = new SecretVault();
        final var records = new ArrayList<Map<String, Object>>();
        final var context = new HashMap<>(Map.of("traceId", "a".repeat(32), "spanId", "b".repeat(16)));
        try (final var handler = new OpenTelemetryLogHandler(
                new SecretRedactor(null, null), vault, Clock.systemUTC(), records::add, session -> context)) {
            final var record = SessionAwareLogRecord.of(
                    Logger.getLogger("otel.test"), "session-a", Level.INFO, "Completed {0} items: {1}; '{2}' {2}");
            final var parameters = new Object[] {3, "password=vault-secret", true};
            record.setParameters(parameters);
            handler.publish(record);
            parameters[1] = "MUTATED";
            context.clear();
            final var frozen = records.getFirst();
            assertEquals(Map.of("stringValue", "Completed 3 items: password=[REDACTED]; {2} true"), frozen.get("body"));
            assertEquals("a".repeat(32), frozen.get("traceId"));
            assertEquals("b".repeat(16), frozen.get("spanId"));
            handler.publish(new LogRecord(Level.INFO, "global"));
            assertFalse(records.getLast().containsKey("traceId"));
            final var bounded = new LogRecord(Level.INFO, "{0}");
            bounded.setParameters(new Object[] {"x".repeat(1_025)});
            handler.publish(bounded);
            assertEquals(
                    Map.of("stringValue", "[parameter omitted]"),
                    records.getLast().get("body"));
            bounded.setMessage("unformatted 'quote'");
            handler.publish(bounded);
            assertEquals(
                    Map.of("stringValue", "unformatted 'quote'"),
                    records.getLast().get("body"));
        }
    }
}
