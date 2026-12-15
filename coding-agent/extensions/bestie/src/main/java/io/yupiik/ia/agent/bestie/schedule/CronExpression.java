/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;
import static java.util.stream.Collectors.joining;

import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** The numeric version-1 five-field dialect, not a platform cron adapter. Compiled values are immutable. */
public final class CronExpression {
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern COMMA = Pattern.compile(",");
    private static final Pattern SLASH = Pattern.compile("/");
    private static final Pattern DASH = Pattern.compile("-");
    private final NavigableSet<Integer> minutes;
    private final NavigableSet<Integer> hours;
    private final NavigableSet<Integer> days;
    private final NavigableSet<Integer> months;
    private final NavigableSet<Integer> weekdays;
    private final List<LocalTime> times;
    private final String canonical;

    private CronExpression(final List<NavigableSet<Integer>> fields) {
        minutes = fields.get(0);
        hours = fields.get(1);
        days = fields.get(2);
        months = fields.get(3);
        weekdays = fields.get(4);
        final var ordered = new ArrayList<LocalTime>(minutes.size() * hours.size());
        for (final var hour : hours) {
            for (final var minute : minutes) {
                ordered.add(LocalTime.of(hour, minute));
            }
        }
        times = List.copyOf(ordered);
        canonical = fields.stream().map(CronExpression::compact).collect(joining(" "));
    }

    private static String compact(final NavigableSet<Integer> values) {
        final var parts = new ArrayList<String>();
        final var iterator = values.iterator();
        int start = iterator.next();
        int end = start;
        while (iterator.hasNext()) {
            final var next = iterator.next();
            if (next == end + 1) {
                end = next;
            } else {
                parts.add(start == end ? Integer.toString(start) : start + "-" + end);
                start = next;
                end = next;
            }
        }
        parts.add(start == end ? Integer.toString(start) : start + "-" + end);
        return String.join(",", parts);
    }

    public static CronExpression compile(final String expression) {
        require(
                expression != null
                        && !expression.isBlank()
                        && expression.length() <= 256
                        && expression.chars().allMatch(it -> it < 128),
                "cron.expression");
        final var fields = SPACE.split(expression.trim(), -1);
        require(fields.length == 5, "cron.fields");
        final var compiled = new CronExpression(List.of(
                field(fields[0], 0, 59, "minute", false),
                field(fields[1], 0, 23, "hour", false),
                field(fields[2], 1, 31, "day-of-month", false),
                field(fields[3], 1, 12, "month", false),
                field(fields[4], 0, 7, "day-of-week", true)));
        // All Gregorian calendar combinations repeat in 400 years, including leap-century boundaries.
        boolean possible = false;
        for (int year = 2000; year < 2400 && !possible; year++) {
            for (final var month : compiled.months) {
                final var first = LocalDate.of(year, month, 1);
                for (int day = 1; day <= first.lengthOfMonth(); day++) {
                    if (compiled.matches(first.withDayOfMonth(day))) {
                        possible = true;
                        break;
                    }
                }
                if (possible) {
                    break;
                }
            }
        }
        require(possible, "cron.calendar has no date in Gregorian cycle");
        return compiled;
    }

    private static NavigableSet<Integer> field(
            final String source, final int min, final int max, final String name, final boolean sundayAlias) {
        final var result = new TreeSet<Integer>();
        for (final var item : COMMA.split(source, -1)) {
            require(!item.isEmpty(), "cron." + name);
            final var stepParts = SLASH.split(item, -1);
            require(stepParts.length <= 2, "cron." + name);
            final var base = stepParts[0];
            final int start;
            final int end;
            if ("*".equals(base)) {
                start = min;
                end = max;
            } else {
                final var range = DASH.split(base, -1);
                require(range.length <= 2, "cron." + name);
                start = number(range[0], min, max, name);
                end = range.length == 2 ? number(range[1], min, max, name) : start;
                require(start <= end, "cron." + name + " descending range");
                require(stepParts.length == 1 || range.length == 2, "cron." + name + " step requires wildcard/range");
            }
            final int step;
            if (stepParts.length == 2) {
                require(NUMBER.matcher(stepParts[1]).matches(), "cron." + name);
                final var positive = new BigInteger(stepParts[1]);
                require(positive.signum() > 0, "cron." + name);
                // A step beyond the field's width selects only its first value; no narrowing overflow.
                step = positive.min(BigInteger.valueOf(end - start + 1L)).intValueExact();
            } else {
                step = 1;
            }
            // long arithmetic prevents malicious large steps wrapping into an unbounded expansion loop.
            for (long value = start; value <= end; value += step) {
                result.add(sundayAlias && value == 7 ? 0 : (int) value);
            }
        }
        require(!result.isEmpty(), "cron." + name);
        return Collections.unmodifiableNavigableSet(result);
    }

    private static int number(final String value, final int min, final int max, final String name) {
        require(NUMBER.matcher(value).matches(), "cron." + name);
        try {
            final var number = Integer.parseInt(value);
            require(number >= min && number <= max, "cron." + name);
            return number;
        } catch (final NumberFormatException ex) {
            throw new TaskValidationService.ValidationException("invalid-definition", "cron." + name);
        }
    }

    public boolean matches(final LocalDate date) {
        if (!months.contains(date.getMonthValue())) {
            return false;
        }
        final var dom = days.contains(date.getDayOfMonth());
        final var dow = weekdays.contains(date.getDayOfWeek().getValue() % 7);
        if (days.size() == 31) {
            return weekdays.size() == 7 || dow;
        }
        if (weekdays.size() == 7) {
            return dom;
        }
        return dom || dow;
    }

    public boolean matchesMonth(final int month) {
        return months.contains(month);
    }

    public List<LocalTime> times() {
        return times;
    }

    public String canonical() {
        return canonical;
    }
}
