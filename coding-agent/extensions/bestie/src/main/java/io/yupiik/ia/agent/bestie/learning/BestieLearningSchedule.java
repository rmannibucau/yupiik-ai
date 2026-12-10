/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.task.TaskValidationService.identifier;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.require;

import io.yupiik.ia.agent.bestie.configuration.BestieLearningConfiguration;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningScheduleConfiguration;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.schedule.ScheduleCalculator;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Model-free built-in automation adapter for the existing coordinator evaluator.
 * No timer, clock, admission, journal writer or consent authority lives here.
 * The coordinator owns activation, evaluation high-water marks and occurrence receipts.
 */
public final class BestieLearningSchedule {
    private final Supplier<Definition> definition;

    public BestieLearningSchedule(final Supplier<Definition> definition) {
        this.definition = Objects.requireNonNull(definition);
    }

    /** A coherent live definition; null means disabled, including when learning itself is disabled. */
    public Definition current() {
        return definition.get();
    }

    public static Definition configured(final String revision, final BestieLearningConfiguration learning) {
        if (learning == null) {
            return null;
        }
        final var schedule = learning.schedule();
        validate(schedule);
        if (!Boolean.TRUE.equals(learning.enabled()) || schedule == null || !Boolean.TRUE.equals(schedule.enabled())) {
            return null;
        }
        return new Definition(revision, schedule.trigger());
    }

    /** Restrict built-in work to hourly elapsed intervals or every-day calendar schedules. */
    public static void validate(final BestieLearningScheduleConfiguration schedule) {
        if (schedule == null) {
            return;
        }
        final var trigger = schedule.trigger();
        // Fusion's root configuration factory materializes absent nested records.
        // Accept only a completely empty disabled definition, never invent a trigger or activation.
        if (!Boolean.TRUE.equals(schedule.enabled())
                && (trigger == null
                        || (trigger.type() == null
                                && trigger.instant() == null
                                && trigger.anchor() == null
                                && trigger.interval() == null
                                && trigger.time() == null
                                && trigger.timezone() == null
                                && trigger.weekdays() == null
                                && trigger.expression() == null))) {
            return;
        }
        new ScheduleCalculator().validate(trigger, null);
        require(
                ("interval".equals(trigger.type()) && Duration.ofHours(1).equals(Duration.parse(trigger.interval())))
                        || ("daily".equals(trigger.type()) && trigger.weekdays() == null),
                "learning.schedule requires an hourly PT1H interval or an every-day calendar trigger");
    }

    /**
     * Evaluation is not admission. Atomically retain evaluator results in the coordinator's schedule state,
     * then consume a due receipt before invoking the lifecycle's scheduled idleTick (never manual tick).
     * Keep the lifecycle's durable BestieLearningCadence reservation and all authorization checks.
     */
    public record Definition(String revision, AutomationDefinition.Trigger trigger) {
        public Definition {
            identifier(revision, "learning schedule revision");
            validate(new BestieLearningScheduleConfiguration(true, trigger));
        }

        public List<ScheduleCalculator.Occurrence> preview(
                final ScheduleCalculator evaluator, final Instant activatedAt, final Instant after, final int count) {
            return evaluator.preview("learning", revision, trigger, activatedAt, after, count);
        }

        public ScheduleCalculator.Evaluation evaluate(
                final ScheduleCalculator evaluator,
                final Instant activatedAt,
                final Instant evaluatedThrough,
                final Instant now) {
            return evaluator.evaluate("learning", revision, trigger, activatedAt, evaluatedThrough, now, null);
        }
    }
}
