/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.core.shell.ShellIO;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** Supplies literal draft values, never occurrences or activation. */
enum BestieAutomationScheduleField {
    FUTURE("Use now + 5 minutes"),
    ANCHOR("Use now (UTC)"),
    LOCAL("Use current time in selected timezone");

    private static final String MANUAL = "Enter value manually";
    private final String shortcut;

    BestieAutomationScheduleField(final String shortcut) {
        this.shortcut = shortcut;
    }

    static BestieAutomationScheduleField forType(final BestieFormSpec.Type type) {
        return switch (type) {
            case FUTURE_INSTANT -> FUTURE;
            case ANCHOR_INSTANT -> ANCHOR;
            case LOCAL_TIME -> LOCAL;
            default -> null;
        };
    }

    CompletionStage<Optional<Object>> edit(
            final ShellIO io, final String title, final Object timezone, final Supplier<Instant> clock) {
        final var zone = this == LOCAL ? zone(timezone) : null;
        final var manualOnly = this == LOCAL && zone == null;
        return io.pick(
                        title + (manualOnly ? " Set a recognized timezone first to use current time." : ""),
                        manualOnly ? List.of(MANUAL) : List.of(MANUAL, shortcut))
                .thenCompose(choice -> {
                    if (choice.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    if (MANUAL.equals(choice.get())) {
                        return io.readLine(title + "; Esc cancels: ")
                                .thenApply(value -> value.map(text -> {
                                    if (text.length() > 65536) {
                                        throw new IllegalArgumentException("Field exceeds limit");
                                    }
                                    return (Object) text;
                                }));
                    }
                    if (manualOnly || !shortcut.equals(choice.get())) {
                        throw new IllegalArgumentException("Invalid schedule shortcut");
                    }
                    final var now = clock.get();
                    return completedFuture(Optional.of(
                            switch (this) {
                                case FUTURE -> now.plus(5, ChronoUnit.MINUTES).toString();
                                case ANCHOR -> now.toString();
                                case LOCAL ->
                                    LocalTime.ofInstant(now, zone)
                                            .truncatedTo(ChronoUnit.MINUTES)
                                            .toString();
                            }));
                });
    }

    private static ZoneId zone(final Object timezone) {
        if (timezone instanceof String text) {
            try {
                return ZoneId.of(text);
            } catch (final DateTimeException ignored) {
                // Manual time entry is still available; the configured zone will be validated on review.
            }
        }
        return null;
    }
}
