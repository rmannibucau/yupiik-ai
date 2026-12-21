/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure calendar arithmetic for the parent coordinator. No clock reads, timers, dispatch, state I/O or model calls.
 * The coordinator must atomically retain pending/expired receipts with evaluatedThrough; evaluation is not admission.
 */
public class ScheduleCalculator {
    public static final Duration DEFAULT_CATCH_UP_AGE = Duration.ofHours(24);
    private static final BigInteger BILLION = BigInteger.valueOf(1_000_000_000);
    private static final Map<String, DayOfWeek> WEEKDAYS = Map.of(
            "MON",
            DayOfWeek.MONDAY,
            "TUE",
            DayOfWeek.TUESDAY,
            "WED",
            DayOfWeek.WEDNESDAY,
            "THU",
            DayOfWeek.THURSDAY,
            "FRI",
            DayOfWeek.FRIDAY,
            "SAT",
            DayOfWeek.SATURDAY,
            "SUN",
            DayOfWeek.SUNDAY);
    private final ReentrantLock cacheLock = new ReentrantLock();
    private final Map<String, CronExpression> cache = new LinkedHashMap<>(128, 0.75f, true);

    public void validate(final AutomationDefinition.Trigger trigger, final Instant creationTime) {
        require(trigger != null, "trigger.type");
        final var kind = TriggerKind.fromWireToken(trigger.type());
        switch (kind) {
            case ONCE -> {
                require(
                        trigger.anchor() == null
                                && trigger.interval() == null
                                && trigger.time() == null
                                && trigger.timezone() == null
                                && trigger.weekdays() == null
                                && trigger.expression() == null,
                        "once fields");
                final var instant = utc(trigger.instant(), "instant");
                require(creationTime == null || instant.isAfter(creationTime), "past one-shot; use explicit run-now");
            }
            case INTERVAL -> {
                require(
                        trigger.instant() == null
                                && trigger.time() == null
                                && trigger.timezone() == null
                                && trigger.weekdays() == null
                                && trigger.expression() == null,
                        "interval fields");
                utc(trigger.anchor(), "anchor");
                TaskValidationService.duration(trigger.interval(), "interval");
            }
            case DAILY -> {
                require(
                        trigger.instant() == null
                                && trigger.anchor() == null
                                && trigger.interval() == null
                                && trigger.expression() == null,
                        "daily fields");
                localTime(trigger.time());
                zone(trigger.timezone());
                if (trigger.weekdays() != null) {
                    require(
                            !trigger.weekdays().isEmpty()
                                    && trigger.weekdays().size() <= 7
                                    && Set.copyOf(trigger.weekdays()).size()
                                            == trigger.weekdays().size()
                                    && WEEKDAYS.keySet().containsAll(trigger.weekdays()),
                            "weekdays");
                }
            }
            case CRON -> {
                require(
                        trigger.instant() == null
                                && trigger.anchor() == null
                                && trigger.interval() == null
                                && trigger.time() == null
                                && trigger.weekdays() == null,
                        "cron fields");
                zone(trigger.timezone());
                cron(trigger.expression());
            }
        }
    }

    /** Exclusive after, inclusive activation boundary. At least five can be requested for every management surface. */
    public List<Occurrence> preview(
            final String automationId,
            final String revision,
            final AutomationDefinition.Trigger trigger,
            final Instant activatedAt,
            final Instant after,
            final int count) {
        identity(automationId, revision);
        validate(trigger, null);
        require(activatedAt != null && after != null && count > 0 && count <= 100, "preview bounds");
        final var kind = evaluationKind(trigger);
        final var result = new ArrayList<Occurrence>(count);
        var cursor = after;
        for (int i = 0; i < count; i++) {
            final var candidate = find(kind, trigger, cursor, true, activatedAt);
            if (candidate == null) {
                break;
            }
            result.add(occurrence(automationId, revision, candidate));
            cursor = candidate.instant();
        }
        return List.copyOf(result);
    }

    /**
     * evaluatedThrough belongs to this exact revision. Passing null starts at activation, never before it.
     * Clock rollback retains the high-water mark. A full queue must retain due rather than discard it.
     */
    public Evaluation evaluate(
            final String automationId,
            final String revision,
            final AutomationDefinition.Trigger trigger,
            final Instant activatedAt,
            final Instant evaluatedThrough,
            final Instant now,
            final Duration catchUpAge) {
        identity(automationId, revision);
        validate(trigger, null);
        require(activatedAt != null && now != null, "evaluation times");
        final var age = catchUpAge == null ? DEFAULT_CATCH_UP_AGE : catchUpAge;
        require(!age.isNegative() && !age.isZero(), "catchUpAge");
        if (evaluatedThrough != null && now.isBefore(evaluatedThrough)) {
            return new Evaluation(evaluatedThrough.toString(), null, null, false, true);
        }
        final var kind = evaluationKind(trigger);
        final var latest = find(kind, trigger, now, false, activatedAt);
        if (latest == null || (evaluatedThrough != null && !latest.instant().isAfter(evaluatedThrough))) {
            return new Evaluation(now.toString(), null, null, false, false);
        }
        final Instant cutoff;
        try {
            cutoff = now.minus(age);
        } catch (final DateTimeException | ArithmeticException ex) {
            throw invalid("catchUpAge overflow");
        }
        if (latest.instant().isBefore(cutoff)) {
            return new Evaluation(now.toString(), null, occurrence(automationId, revision, latest), false, false);
        }
        final var previous = find(kind, trigger, previousInstant(latest.instant()), false, activatedAt);
        final var coalesced = previous != null
                && !previous.instant().isBefore(cutoff)
                && (evaluatedThrough == null || previous.instant().isAfter(evaluatedThrough));
        final var expired = find(kind, trigger, previousInstant(cutoff), false, activatedAt);
        return new Evaluation(
                now.toString(),
                occurrence(automationId, revision, latest),
                expired != null
                                && (evaluatedThrough == null
                                        || expired.instant().isAfter(evaluatedThrough))
                        ? occurrence(automationId, revision, expired)
                        : null,
                coalesced,
                false);
    }

    private TriggerKind evaluationKind(final AutomationDefinition.Trigger trigger) {
        require(trigger != null && trigger.type() != null, "trigger.type");
        final var kind = TriggerKind.findWireToken(trigger.type());
        // Stock validation rejects unknown tokens. Keep the prior daily behavior if an override accepts one.
        return kind == null ? TriggerKind.DAILY : kind;
    }

    private Candidate find(
            final TriggerKind kind,
            final AutomationDefinition.Trigger trigger,
            final Instant boundary,
            final boolean forward,
            final Instant activatedAt) {
        try {
            return switch (kind) {
                case ONCE -> {
                    final var instant = utc(trigger.instant(), "instant");
                    yield eligible(instant, boundary, forward, activatedAt)
                            ? new Candidate(instant, null, ZoneOffset.UTC, "UTC", "none", null)
                            : null;
                }
                case INTERVAL -> interval(trigger, boundary, forward, activatedAt);
                case DAILY, CRON -> calendar(kind, trigger, boundary, forward, activatedAt);
            };
        } catch (final DateTimeException | ArithmeticException ex) {
            throw invalid("schedule evaluation range");
        }
    }

    private Candidate interval(
            final AutomationDefinition.Trigger trigger,
            final Instant boundary,
            final boolean forward,
            final Instant activatedAt) {
        final var anchor = utc(trigger.anchor(), "anchor");
        final var period = TaskValidationService.duration(trigger.interval(), "interval");
        final var step =
                BigInteger.valueOf(period.getSeconds()).multiply(BILLION).add(BigInteger.valueOf(period.getNano()));
        final var lower = forward && boundary.isBefore(activatedAt) ? previousInstant(activatedAt) : boundary;
        final var difference = nanos(lower).subtract(nanos(anchor));
        // Mathematical floor division (BigInteger.divide truncates towards zero).
        final var qr = difference.divideAndRemainder(step);
        var index = qr[0];
        if (difference.signum() < 0 && qr[1].signum() != 0) {
            index = index.subtract(BigInteger.ONE);
        }
        if (forward) {
            index = index.add(BigInteger.ONE).max(BigInteger.ZERO);
        }
        if (index.signum() < 0) {
            return null;
        }
        final var secondsNanos = nanos(anchor).add(index.multiply(step)).divideAndRemainder(BILLION);
        final var instant = Instant.ofEpochSecond(secondsNanos[0].longValueExact(), secondsNanos[1].longValueExact());
        return eligible(instant, boundary, forward, activatedAt)
                ? new Candidate(instant, null, ZoneOffset.UTC, "UTC", "none", index.toString())
                : null;
    }

    private Candidate calendar(
            final TriggerKind kind,
            final AutomationDefinition.Trigger trigger,
            final Instant boundary,
            final boolean forward,
            final Instant activatedAt) {
        final var zone = zone(trigger.timezone());
        final var expression = kind == TriggerKind.CRON ? cron(trigger.expression()) : null;
        final var times = expression == null ? List.of(localTime(trigger.time())) : expression.times();
        final var start = forward && boundary.isBefore(activatedAt) ? activatedAt : boundary;
        // A skipped civil day (e.g. Pacific/Apia) can resolve on the following date.
        var date = start.atZone(zone).toLocalDate().minusDays(forward ? 1 : 0);
        int work = 0;
        for (int days = 0; days <= 146098; days++) {
            if (++work > 300000) {
                throw new TaskValidationService.ValidationException("not-ready", "schedule evaluation work limit");
            }
            if (expression != null && !expression.matchesMonth(date.getMonthValue())) {
                date = forward
                        ? date.withDayOfMonth(1).plusMonths(1)
                        : date.withDayOfMonth(1).minusDays(1);
                continue;
            }
            final var match = expression == null
                    ? trigger.weekdays() == null
                            || trigger.weekdays().stream().map(WEEKDAYS::get).anyMatch(date.getDayOfWeek()::equals)
                    : expression.matches(date);
            Candidate best = null;
            if (match) {
                for (final var time : times) {
                    if (++work > 300000) {
                        throw new TaskValidationService.ValidationException(
                                "not-ready", "schedule evaluation work limit");
                    }
                    final var candidate = resolve(date.atTime(time), zone);
                    if (eligible(candidate.instant(), boundary, forward, activatedAt)
                            && (best == null || better(candidate, best, forward))) {
                        best = candidate;
                    }
                }
            }
            if (best != null) {
                // For reverse searches, also explain a skipped prior civil day's colliding nominal match.
                if (!forward) {
                    final var prior = date.minusDays(1);
                    final var priorMatches = expression == null
                            ? trigger.weekdays() == null
                                    || trigger.weekdays().stream()
                                            .map(WEEKDAYS::get)
                                            .anyMatch(prior.getDayOfWeek()::equals)
                            : expression.matches(prior);
                    if (priorMatches) {
                        for (final var time : times) {
                            final var candidate = resolve(prior.atTime(time), zone);
                            if (candidate.instant().equals(best.instant())
                                    && candidate.nominal().isBefore(best.nominal())) {
                                best = candidate;
                            }
                        }
                    }
                }
                return best;
            }
            if (!forward && date.isBefore(activatedAt.atZone(zone).toLocalDate().minusDays(1))) {
                return null;
            }
            date = date.plusDays(forward ? 1 : -1);
        }
        throw new TaskValidationService.ValidationException("not-ready", "schedule Gregorian-cycle evaluation limit");
    }

    private boolean better(final Candidate value, final Candidate previous, final boolean forward) {
        final var compare = value.instant().compareTo(previous.instant());
        return compare == 0 ? value.nominal().isBefore(previous.nominal()) : forward ? compare < 0 : compare > 0;
    }

    private Candidate resolve(final LocalDateTime nominal, final ZoneId zone) {
        final var offsets = zone.getRules().getValidOffsets(nominal);
        if (offsets.isEmpty()) {
            final var transition = zone.getRules().getTransition(nominal);
            return new Candidate(
                    transition.getInstant(), nominal, transition.getOffsetAfter(), zone.getId(), "gap-forward", null);
        }
        // ZoneRules orders overlap offsets with the earlier instant first.
        final var offset = offsets.getFirst();
        return new Candidate(
                nominal.toInstant(offset),
                nominal,
                offset,
                zone.getId(),
                offsets.size() > 1 ? "overlap-earlier" : "none",
                null);
    }

    private boolean eligible(
            final Instant instant, final Instant boundary, final boolean forward, final Instant activatedAt) {
        return !instant.isBefore(activatedAt) && (forward ? instant.isAfter(boundary) : !instant.isAfter(boundary));
    }

    private Occurrence occurrence(final String id, final String revision, final Candidate candidate) {
        // Resolved instant is the coalescence identity for gap collisions; interval index is durable anchor-relative
        // identity.
        final var key = id + "/" + revision + "/"
                + (candidate.index() == null ? candidate.instant() : "interval-" + candidate.index());
        return new Occurrence(
                key,
                candidate.instant().toString(),
                candidate.nominal() == null ? null : candidate.nominal().toString(),
                candidate.zone(),
                candidate.offset().toString(),
                candidate.adjustment(),
                candidate.index());
    }

    private CronExpression cron(final String expression) {
        cacheLock.lock();
        try {
            final var found = cache.get(expression);
            if (found != null) {
                return found;
            }
            final var compiled = CronExpression.compile(expression);
            if (cache.size() >= 128) {
                cache.remove(cache.keySet().iterator().next());
            }
            cache.put(expression, compiled);
            return compiled;
        } finally {
            cacheLock.unlock();
        }
    }

    private ZoneId zone(final String value) {
        require(
                value != null && ZoneId.getAvailableZoneIds().contains(value),
                "timezone must be an explicit IANA zone");
        return ZoneId.of(value);
    }

    private LocalTime localTime(final String value) {
        require(value != null && value.length() == 5 && value.charAt(2) == ':', "time HH:mm");
        try {
            return LocalTime.parse(value);
        } catch (final DateTimeException ex) {
            throw invalid("time HH:mm");
        }
    }

    private Instant utc(final String value, final String field) {
        require(value != null && value.length() <= 64 && value.endsWith("Z"), field + " UTC instant");
        try {
            return Instant.parse(value);
        } catch (final DateTimeException ex) {
            throw invalid(field);
        }
    }

    private static void identity(final String id, final String revision) {
        identifier(id, "automationId");
        identifier(revision, "revision");
    }

    private BigInteger nanos(final Instant value) {
        return BigInteger.valueOf(value.getEpochSecond()).multiply(BILLION).add(BigInteger.valueOf(value.getNano()));
    }

    private Instant previousInstant(final Instant instant) {
        return instant.equals(Instant.MIN) ? instant : instant.minusNanos(1);
    }

    private static TaskValidationService.ValidationException invalid(final String field) {
        return new TaskValidationService.ValidationException("invalid-definition", field);
    }

    private record Candidate(
            Instant instant, LocalDateTime nominal, ZoneOffset offset, String zone, String adjustment, String index) {}

    @JsonModel
    public record Occurrence(
            String key,
            String instant,
            String nominalLocal,
            String timezone,
            String offset,
            String adjustment,
            String intervalIndex) {}

    /** expired is a bounded latest-expired receipt marker, not an unbounded list of every missed occurrence. */
    @JsonModel
    public record Evaluation(
            String evaluatedThrough, Occurrence due, Occurrence expired, boolean coalesced, boolean clockRollback) {}
}
