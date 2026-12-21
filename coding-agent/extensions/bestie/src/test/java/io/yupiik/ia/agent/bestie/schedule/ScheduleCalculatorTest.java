/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.schedule;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.task.TaskValidationService;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ScheduleCalculatorTest {
    private final ScheduleCalculator calculator = new ScheduleCalculator();
    private final Instant epoch = Instant.parse("2000-01-01T00:00:00Z");

    @Test
    void previewAndEvaluateUseOverriddenValidation() {
        final var trigger = new AutomationDefinition.Trigger(
                "once", epoch.plusSeconds(60).toString(), null, null, null, null, null, null);
        final var rejected = new IllegalStateException("override rejected trigger");
        final var validating = new ScheduleCalculator() {
            @Override
            public void validate(final AutomationDefinition.Trigger candidate, final Instant creationTime) {
                assertSame(trigger, candidate);
                assertNull(creationTime);
                throw rejected;
            }
        };
        assertSame(
                rejected,
                assertThrows(
                        IllegalStateException.class,
                        () -> validating.preview("automation", "revision", trigger, epoch, epoch, 1)));
        assertSame(
                rejected,
                assertThrows(
                        IllegalStateException.class,
                        () -> validating.evaluate("automation", "revision", trigger, epoch, null, epoch, null)));
    }

    @Test
    void preservesDailyEvaluationForAnExtensionAcceptedByOverriddenValidation() {
        final var daily = new AutomationDefinition.Trigger("daily", null, null, null, "12:00", "UTC", null, null);
        final var extension =
                new AutomationDefinition.Trigger("custom-daily", null, null, null, "12:00", "UTC", null, null);
        final var validating = new ScheduleCalculator() {
            @Override
            public void validate(final AutomationDefinition.Trigger candidate, final Instant creationTime) {
                super.validate(candidate == extension ? daily : candidate, creationTime);
            }
        };
        assertTriggerTypeError(extension);
        assertEquals(
                calculator.preview("automation", "revision", daily, epoch, epoch, 2),
                validating.preview("automation", "revision", extension, epoch, epoch, 2));
        final var now = epoch.plusSeconds(12 * 60 * 60);
        assertEquals(
                calculator.evaluate("automation", "revision", daily, epoch, null, now, null),
                validating.evaluate("automation", "revision", extension, epoch, null, now, null));
    }

    @Test
    void rejectsMissingAndNonExactTriggerTypesWithTheSameFieldError() {
        assertTriggerTypeError(null);
        for (final var type : Arrays.asList(null, "", "manual", "ONCE", " cron", "daily ", "future-trigger")) {
            assertTriggerTypeError(new AutomationDefinition.Trigger(type, null, null, null, null, null, null, null));
        }
    }

    private void assertTriggerTypeError(final AutomationDefinition.Trigger trigger) {
        final var error = assertThrows(
                TaskValidationService.ValidationException.class, () -> calculator.validate(trigger, epoch));
        assertEquals("invalid-definition", error.code());
        assertEquals("trigger.type", error.field());
        assertEquals("invalid-definition: trigger.type", error.getMessage());
    }

    @Test
    void rejectsEveryUnsupportedCronFormAndReportsTheField() {
        for (final var expression : List.of(
                "",
                "* * * *",
                "* * * * * *",
                "@daily",
                "TZ=UTC * * * * *",
                "* * * * MON",
                "60 * * * *",
                "* 24 * * *",
                "* * 0 * *",
                "* * * 13 *",
                "* * * * 8",
                "1,,2 * * * *",
                "1, * * * *",
                "2-1 * * * *",
                "*/0 * * * *",
                "*/-1 * * * *",
                "2/3 * * * *",
                "* * ? * *",
                "0 0 L * *",
                "0 0 1W * *",
                "0 0 * * 1#2",
                "0 0 * * * echo x",
                "0 0 * * é",
                " ".repeat(257))) {
            final var error = assertThrows(
                    TaskValidationService.ValidationException.class,
                    () -> CronExpression.compile(expression),
                    expression);
            assertEquals("invalid-definition", error.code());
            assertTrue(error.field().startsWith("cron."), error.field());
        }
        assertEquals(
                "cron.minute",
                assertThrows(
                                TaskValidationService.ValidationException.class,
                                () -> CronExpression.compile("60 * * * *"))
                        .field());
    }

    @Test
    void expandsNumericFieldsCanonicalizesSundayAndUsesExpandedSetOrSemantics() {
        final var first = CronExpression.compile("0,15-45/15 0-23/12 * * 7");
        assertEquals(CronExpression.compile("0,15,30,45 0,12 * * 0").canonical(), first.canonical());
        assertTrue(first.matches(LocalDate.of(2026, 11, 29)));
        assertFalse(first.matches(LocalDate.of(2026, 11, 30)));
        assertEquals(8, first.times().size());
        assertEquals(
                "0",
                CronExpression.compile("*/214748364800000000 * * * *")
                        .canonical()
                        .split(" ")[0]);
        final var all = CronExpression.compile("* * * * *").canonical();
        assertTrue(all.length() <= 256);
        assertEquals(all, CronExpression.compile(all).canonical());
        assertDoesNotThrow(() -> CronExpression.compile("0 0 * * *" + " ".repeat(247)));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> CronExpression.compile("0 0 * * *" + " ".repeat(248)));
        assertThrows(UnsupportedOperationException.class, () -> first.times().clear());
        final var or = CronExpression.compile("0 0 1 * 1");
        assertTrue(or.matches(LocalDate.of(2026, 12, 1))); // day 1, not Monday
        assertTrue(or.matches(LocalDate.of(2026, 12, 7))); // Monday, not day 1
        assertFalse(or.matches(LocalDate.of(2026, 12, 8)));
        final var fullDom = CronExpression.compile("0 0 1-31 * 1");
        assertFalse(fullDom.matches(LocalDate.of(2026, 12, 1)));
        assertTrue(fullDom.matches(LocalDate.of(2026, 12, 7)));
        final var fullDow = CronExpression.compile("0 0 1 * 0-7");
        assertTrue(fullDow.matches(LocalDate.of(2026, 12, 1)));
        assertFalse(fullDow.matches(LocalDate.of(2026, 12, 7)));
        assertTrue(CronExpression.compile("0 0 31 2 1").matches(LocalDate.of(2026, 2, 2)));
        for (final var expression : List.of("0 0 30 2 *", "0 0 31 2 0-7", "0 0 31 4 *")) {
            assertThrows(TaskValidationService.ValidationException.class, () -> CronExpression.compile(expression));
        }
    }

    @Test
    void leapCenturiesAndImpossibleDaysNeverRollForward() {
        final var occurrences = calculator.preview(
                "a", "r", cron("0 0 29 2 *", "UTC"), epoch, Instant.parse("2096-02-29T00:00:00Z"), 5);
        assertEquals("2104-02-29T00:00:00Z", occurrences.getFirst().instant());
        assertEquals("2120-02-29T00:00:00Z", occurrences.getLast().instant());
        assertEquals(5, occurrences.size());
    }

    @Test
    void gapsFoldsAndCollidingCronMatchesResolveOnceWithStableIdentity() {
        final var gap = cron("0,15,30,45 2,3 * * *", "Europe/Paris");
        final var occurrences = calculator.preview("a", "r", gap, epoch, Instant.parse("2026-03-29T00:59:59Z"), 5);
        assertEquals("2026-03-29T01:00:00Z", occurrences.getFirst().instant());
        assertEquals("2026-03-29T02:00", occurrences.getFirst().nominalLocal());
        assertEquals("gap-forward", occurrences.getFirst().adjustment());
        assertEquals("Europe/Paris", occurrences.getFirst().timezone());
        assertEquals("+02:00", occurrences.getFirst().offset());
        assertEquals("2026-03-29T01:15:00Z", occurrences.get(1).instant());
        final var due = calculator.evaluate(
                "a",
                "r",
                gap,
                epoch,
                Instant.parse("2026-03-29T00:59:59Z"),
                Instant.parse("2026-03-29T01:00:00Z"),
                null);
        assertEquals(occurrences.getFirst(), due.due());
        final var fold = calculator.preview(
                "a", "r", daily("02:30", "Europe/Paris", null), epoch, Instant.parse("2026-10-24T23:00:00Z"), 2);
        assertEquals("2026-10-25T00:30:00Z", fold.getFirst().instant());
        assertEquals("overlap-earlier", fold.getFirst().adjustment());
        assertEquals("2026-10-26T01:30:00Z", fold.getLast().instant());
        assertNull(calculator
                .evaluate(
                        "a",
                        "r",
                        daily("02:30", "Europe/Paris", null),
                        epoch,
                        Instant.parse(fold.getFirst().instant()),
                        Instant.parse("2026-10-25T01:30:00Z"),
                        null)
                .due());
    }

    @Test
    void entireSkippedCivilDayCoalescesWithOrdinaryMidnight() {
        final var trigger = cron("0 0 * * *", "Pacific/Apia");
        final var after = Instant.parse("2011-12-29T10:00:00Z");
        final var next = calculator.preview("a", "r", trigger, epoch, after, 2);
        assertEquals("2011-12-30T10:00:00Z", next.getFirst().instant());
        assertEquals("2011-12-30T00:00", next.getFirst().nominalLocal());
        assertEquals("2011-12-31T10:00:00Z", next.getLast().instant());
        final var evaluation = calculator.evaluate(
                "a", "r", trigger, epoch, after, Instant.parse(next.getFirst().instant()), null);
        assertEquals(next.getFirst(), evaluation.due());
    }

    @Test
    void catchUpLatestExpiryBoundaryRollbackAndRevisionActivationAreDeterministic() {
        final var trigger = cron("* * * * *", "UTC");
        final var now = Instant.parse("2026-11-26T12:34:56Z");
        final var result = calculator.evaluate("a", "r1", trigger, epoch, epoch, now, null);
        assertEquals("2026-11-26T12:34:00Z", result.due().instant());
        assertTrue(result.coalesced());
        assertEquals("2026-11-25T12:34:00Z", result.expired().instant());
        assertNull(
                calculator.evaluate("a", "r1", trigger, epoch, now, now, null).due());
        final var rollback = calculator.evaluate("a", "r1", trigger, epoch, now, now.minusSeconds(3600), null);
        assertTrue(rollback.clockRollback());
        assertEquals(now.toString(), rollback.evaluatedThrough());
        final var edited = calculator.evaluate("a", "r2", trigger, now, null, now, null);
        assertNull(edited.due());
        final var later = calculator.preview("a", "r2", trigger, now, now, 5);
        assertEquals("2026-11-26T12:35:00Z", later.getFirst().instant());
        assertTrue(later.getFirst().key().startsWith("a/r2/"));
        final var once = once(now.minus(Duration.ofHours(24)).toString());
        assertNotNull(
                calculator.evaluate("a", "r", once, epoch, null, now, null).due());
        final var expired = calculator.evaluate("a", "r", once, epoch, null, now.plusNanos(1), null);
        assertNull(expired.due());
        assertNotNull(expired.expired());
    }

    @Test
    void anchoredIntervalsKeepIndexAcrossRestartAndLargeNanosecondDistances() {
        final var trigger = new AutomationDefinition.Trigger(
                "interval", null, "1900-01-01T00:00:00Z", "PT0.000000001S", null, null, null, null);
        final var now = Instant.parse("2300-01-01T00:00:00Z");
        final var first = calculator.evaluate("a", "r", trigger, epoch, null, now, null);
        assertEquals(now.toString(), first.due().instant());
        assertTrue(new BigInteger(first.due().intervalIndex()).compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        assertEquals(first, calculator.evaluate("a", "r", trigger, epoch, null, now, null));
        assertNull(calculator.evaluate("a", "r", trigger, epoch, now, now, null).due());
        final var anchored = new AutomationDefinition.Trigger(
                "interval", null, "2026-01-01T00:00:00Z", "PT7M", null, null, null, null);
        final var preview = calculator.preview("a", "r", anchored, Instant.parse("2026-01-01T00:05:00Z"), epoch, 1);
        assertEquals("2026-01-01T00:07:00Z", preview.getFirst().instant());
        assertEquals("1", preview.getFirst().intervalIndex());
        assertTrue(preview.getFirst().key().endsWith("interval-1"));
        final var centuries = new AutomationDefinition.Trigger(
                "interval", null, "1900-01-01T00:00:00Z", "P146097D", null, null, null, null);
        assertEquals(
                "2300-01-01T00:00:00Z",
                calculator
                        .preview("a", "r", centuries, epoch, epoch, 1)
                        .getFirst()
                        .instant());
    }

    @Test
    void validatesStrictTriggerFieldsTimeZonesIdsAndOneShotCreation() {
        for (final var zone : List.of("+01:00", "", "Not/AZone")) {
            assertThrows(
                    TaskValidationService.ValidationException.class,
                    () -> calculator.validate(cron("0 0 * * *", zone), null));
        }
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(cron("0 0 * * *", null), null));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(once(epoch.toString()), epoch));
        assertDoesNotThrow(() -> calculator.validate(once(epoch.plusNanos(1).toString()), epoch));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(once("2026-01-01T01:00:00+01:00"), null));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(daily("8:30", "UTC", null), null));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(daily("08:30", "UTC", List.of()), null));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.validate(daily("08:30", "UTC", List.of("MON", "MON")), null));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.preview("../a", "r", cron("0 0 * * *", "UTC"), epoch, epoch, 5));
        assertThrows(
                TaskValidationService.ValidationException.class,
                () -> calculator.preview("a", "r", cron("0 0 * * *", "UTC"), epoch, epoch, 101));
        final var mixed =
                new AutomationDefinition.Trigger("cron", epoch.toString(), null, null, null, "UTC", null, "0 0 * * *");
        assertThrows(TaskValidationService.ValidationException.class, () -> calculator.validate(mixed, null));
        final var weekdays = calculator.preview(
                "a", "r", daily("08:30", "UTC", List.of("MON")), epoch, Instant.parse("2026-11-27T00:00:00Z"), 5);
        assertEquals("2026-11-30T08:30:00Z", weekdays.getFirst().instant());
    }

    private AutomationDefinition.Trigger cron(final String expression, final String zone) {
        return new AutomationDefinition.Trigger("cron", null, null, null, null, zone, null, expression);
    }

    private AutomationDefinition.Trigger daily(final String time, final String zone, final List<String> days) {
        return new AutomationDefinition.Trigger("daily", null, null, null, time, zone, days, null);
    }

    private AutomationDefinition.Trigger once(final String instant) {
        return new AutomationDefinition.Trigger("once", instant, null, null, null, null, null, null);
    }
}
