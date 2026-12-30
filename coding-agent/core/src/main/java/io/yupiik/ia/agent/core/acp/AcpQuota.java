/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import io.yupiik.ia.agent.core.agent.AgentEvent.UsageUpdated.Quota;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** A connection-wide ACP account quota snapshot, in the order reported by the peer. */
public record AcpQuota(List<Pool> pools) {
    public AcpQuota {
        pools = List.copyOf(pools);
    }

    public record Pool(String poolId, String label, String description, String state, List<Meter> meters) {
        public Pool {
            meters = List.copyOf(meters);
        }
    }

    public record Meter(
            String meterId,
            String label,
            Double usedPercent,
            BigDecimal used,
            BigDecimal limit,
            BigDecimal remaining,
            String unit,
            String window,
            Instant resetsAt,
            String status) {}

    /** The allowance identified by a quota-exceeded error; all fields may be absent. */
    public record Exceeded(String poolId, String meterId, Instant resetsAt) {}

    static AcpQuota parse(final Map<String, Object> payload) {
        if (!(payload.get("pools") instanceof List<?> values)) {
            return null;
        }
        final var pools = new ArrayList<Pool>();
        for (final var value : values) {
            if (!(value instanceof Map<?, ?> pool)
                    || string(pool.get("poolId")) == null
                    || !(pool.get("meters") instanceof List<?> measurements)) {
                return null;
            }
            final var meters = new ArrayList<Meter>();
            for (final var measurement : measurements) {
                if (!(measurement instanceof Map<?, ?> meter) || string(meter.get("meterId")) == null) {
                    return null;
                }
                final var percent = decimal(meter.get("usedPercent"));
                meters.add(new Meter(
                        string(meter.get("meterId")),
                        string(meter.get("label")),
                        percent == null || !Double.isFinite(percent.doubleValue()) ? null : percent.doubleValue(),
                        decimal(meter.get("used")),
                        decimal(meter.get("limit")),
                        decimal(meter.get("remaining")),
                        string(meter.get("unit")),
                        string(meter.get("window")),
                        instant(meter.get("resetsAt")),
                        string(meter.get("status"))));
            }
            pools.add(new Pool(
                    string(pool.get("poolId")),
                    string(pool.get("label")),
                    string(pool.get("description")),
                    string(pool.get("state")),
                    meters));
        }
        return new AcpQuota(pools);
    }

    static Exceeded exceeded(final Object value) {
        if (!(value instanceof Map<?, ?> data)) {
            return new Exceeded(null, null, null);
        }
        return new Exceeded(string(data.get("poolId")), string(data.get("meterId")), instant(data.get("resetsAt")));
    }

    Quota display(final UnaryOperator<String> label) {
        if (pools.isEmpty()) {
            return Quota.NONE;
        }
        final var plan = pools.stream()
                .filter(pool -> "codex".equals(pool.poolId()))
                .findFirst()
                .orElseGet(() -> pools.stream()
                        .filter(pool -> !"credits".equals(pool.poolId()))
                        .findFirst()
                        .orElse(pools.getFirst()));
        final var windows = new ArrayList<Quota.Window>();
        Quota.Window primary = null;
        String credits = null;
        for (final var pool : pools) {
            for (final var meter : pool.meters()) {
                if ("credits".equals(pool.poolId()) && "balance".equals(meter.meterId())) {
                    if (meter.remaining() != null) {
                        credits = meter.remaining().toString();
                    }
                    continue;
                }
                final var name = meter.label() == null ? meter.meterId() : meter.label();
                final var kind = pool == plan ? meter.meterId() : pool.poolId() + "/" + meter.meterId();
                final var window = new Quota.Window(
                        label.apply(kind),
                        label.apply(name),
                        meter.usedPercent(),
                        seconds(meter.window()),
                        meter.resetsAt() == null ? null : meter.resetsAt().getEpochSecond());
                windows.add(window);
                if (pool == plan && "primary".equals(meter.meterId())) {
                    primary = window;
                }
            }
        }
        return new Quota(
                true,
                true,
                label.apply(plan.label() == null ? plan.poolId() : plan.label()),
                primary == null ? null : primary.usedPercent(),
                primary == null || primary.windowSeconds() == null ? 0 : primary.windowSeconds(),
                primary == null || primary.resetAtEpochSeconds() == null ? 0 : primary.resetAtEpochSeconds(),
                primary == null ? null : primary.label(),
                credits,
                false,
                List.copyOf(windows));
    }

    private static String string(final Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static Instant instant(final Object value) {
        if (value instanceof String text) {
            try {
                return Instant.parse(text);
            } catch (final DateTimeParseException ignored) {
                // Optional measurement.
            }
        }
        return null;
    }

    private static Long seconds(final String value) {
        if (value != null) {
            try {
                final var duration = Duration.parse(value);
                return duration.isPositive() ? duration.getSeconds() : null;
            } catch (final DateTimeParseException | ArithmeticException ignored) {
                // Calendar months do not have a fixed number of seconds.
            }
        }
        return null;
    }

    private static BigDecimal decimal(final Object value) {
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString());
            } catch (final NumberFormatException ignored) {
                // Optional measurement.
            }
        }
        return null;
    }
}
