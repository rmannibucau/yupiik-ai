/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.core.shell.ShellIO;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

final class BestieTimezoneChooser {
    private static final String MANUAL = "Enter timezone ID manually";
    private static final String SEARCH = "Search timezones";
    private static final List<String> ZONES =
            ZoneId.getAvailableZoneIds().stream().sorted().toList();

    private BestieTimezoneChooser() {}

    static String systemZone() {
        return ZoneId.systemDefault().getId();
    }

    static CompletionStage<Optional<String>> edit(final ShellIO io, final String title) {
        final var systemZone = systemZone();
        final var local = "Use system timezone (" + systemZone + ")";
        final var options = new ArrayList<>(List.of(MANUAL, SEARCH, "UTC"));
        if (!"UTC".equals(systemZone)) {
            options.add(local);
        }
        return io.pick(title + " - timezone (Esc cancels)", options).thenCompose(choice -> {
            if (choice.isEmpty()) {
                return completedFuture(Optional.empty());
            }
            if (!options.contains(choice.get())) {
                throw new IllegalArgumentException("Invalid timezone selection");
            }
            return switch (choice.get()) {
                case MANUAL -> manual(io);
                case SEARCH -> search(io, title);
                case "UTC" -> completedFuture(choice);
                default -> completedFuture(Optional.of(systemZone));
            };
        });
    }

    private static CompletionStage<Optional<String>> manual(final ShellIO io) {
        return io.readLine("Timezone ID, e.g. Europe/Paris or UTC (Esc cancels): ")
                .thenApply(value -> value.map(text -> {
                    if (text.length() > 65536) {
                        throw new IllegalArgumentException("Field exceeds limit");
                    }
                    return text; // The owner's validator decides which literal IDs are accepted.
                }));
    }

    private static CompletionStage<Optional<String>> search(final ShellIO io, final String title) {
        return io.readLine("Filter by city or region (blank lists all; Esc cancels): ")
                .thenCompose(query -> {
                    if (query.isEmpty()) {
                        return completedFuture(Optional.empty());
                    }
                    final var filter =
                            query.get().strip().toLowerCase(Locale.ROOT).replace(' ', '_');
                    final var options = new ArrayList<>(List.of(SEARCH, MANUAL));
                    ZONES.stream()
                            .filter(zone -> zone.toLowerCase(Locale.ROOT).contains(filter))
                            .forEach(options::add);
                    return io.pick(title + " - " + (options.size() - 2) + " matching timezones", options)
                            .thenCompose(choice -> {
                                if (choice.isEmpty()) {
                                    return completedFuture(Optional.empty());
                                }
                                if (!options.contains(choice.get())) {
                                    throw new IllegalArgumentException("Invalid timezone selection");
                                }
                                return switch (choice.get()) {
                                    case SEARCH -> search(io, title);
                                    case MANUAL -> manual(io);
                                    default -> completedFuture(choice);
                                };
                            });
                });
    }
}
