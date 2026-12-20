/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/** Render-thread-only, session-local projection. Never owns or mutates a child transcript. */
public final class SubagentActivity {
    private static final long ROTATION_MILLIS = 10_000;
    private static final int LINE_CHARS = 240;
    private static final Pattern MARKERS = Pattern.compile("<<<yca:[^>]*>>>|<!-- yca:[^>]*-->");
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");
    private final List<String> order = new ArrayList<>();
    private final List<String> slots = new ArrayList<>();

    private enum Mode {
        ROLLING,
        SEPARATE,
        INLINE
    }

    private Mode mode = Mode.ROLLING;
    private boolean paused;
    private long nextRotation = -1;

    /** Active ids are supplied in registry spawn order. Completed ids are not retained. */
    public List<String> visible(
            final List<String> active,
            final int configured,
            final int availableRows,
            final ToIntFunction<String> height,
            final long now,
            final boolean interacting) {
        final var activeIds = new HashSet<>(active);
        order.removeIf(id -> !activeIds.contains(id));
        for (final var id : active) {
            if (!order.contains(id)) {
                order.add(id);
            }
        }
        final var capacity = rolling() ? Math.min(Math.max(0, configured), Math.max(0, availableRows - 1)) : 0;
        while (slots.size() > capacity) {
            slots.removeLast();
        }
        // Replace a removed slot in place, rather than compacting all surviving cards.
        for (int i = 0; i < slots.size(); i++) {
            if (!activeIds.contains(slots.get(i))) {
                slots.set(i, null);
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i) == null) {
                for (final var id : order) {
                    if (!slots.contains(id)) {
                        slots.set(i, id);
                        break;
                    }
                }
            }
        }
        slots.removeIf(id -> id == null);
        if (slots.isEmpty() || order.size() <= slots.size() || paused || interacting || nextRotation < 0) {
            nextRotation = now + ROTATION_MILLIS;
        } else if (now >= nextRotation) {
            page(1, now);
        }
        // Grow from the current page, not from the beginning of the registry.
        while (slots.size() < Math.min(capacity, order.size())) {
            final var start = slots.isEmpty() ? 0 : (order.indexOf(slots.getLast()) + 1) % order.size();
            for (int i = 0; i < order.size(); i++) {
                final var candidate = order.get((start + i) % order.size());
                if (!slots.contains(candidate)) {
                    slots.add(candidate);
                    break;
                }
            }
        }
        fit(availableRows, height);
        return List.copyOf(slots);
    }

    private void fit(final int availableRows, final ToIntFunction<String> height) {
        final var budget = Math.max(0, availableRows - 1);
        int used = 0;
        int count = 0;
        for (final var id : slots) {
            // A single card may use fewer than its maximum lines on a small terminal.
            final var rows = Math.min(budget, Math.max(1, height.applyAsInt(id)));
            if (used + rows > budget) {
                break;
            }
            used += rows;
            count++;
        }
        slots.subList(count, slots.size()).clear();
    }

    /** Manual navigation also restarts the automatic rotation interval. */
    public void page(final int direction, final long now) {
        if (!slots.isEmpty() && order.size() > slots.size()) {
            final var start = direction < 0
                    ? Math.floorMod(order.indexOf(slots.getFirst()) - slots.size(), order.size())
                    : (order.indexOf(slots.getLast()) + 1) % order.size();
            for (int i = 0; i < slots.size(); i++) {
                slots.set(i, order.get((start + i) % order.size()));
            }
        }
        nextRotation = now + ROTATION_MILLIS;
    }

    public boolean command(final String argument, final long now) {
        switch (argument == null ? "" : argument.strip()) {
            case "rolling" -> mode = Mode.ROLLING;
            case "separate" -> mode = Mode.SEPARATE;
            case "inline" -> mode = Mode.INLINE;
            case "previous", "prev" -> page(-1, now);
            case "next" -> page(1, now);
            case "pause" -> paused = true;
            case "resume" -> paused = false;
            default -> {
                return false;
            }
        }
        nextRotation = now + ROTATION_MILLIS;
        return true;
    }

    public boolean rolling() {
        return mode == Mode.ROLLING;
    }

    public boolean inline() {
        return mode == Mode.INLINE;
    }

    public boolean paused() {
        return paused;
    }

    /** Reads only the capture's bounded activity projection, never the full transcript. */
    public static List<String> recentOutput(final ConversationTranscript capture, final boolean showThinking) {
        final var text = capture.recentOutputTail(showThinking);
        final var clean = CONTROLS.matcher(MARKERS.matcher(text).replaceAll("")).replaceAll("");
        final var lines = new ArrayList<String>(4);
        for (final var line : clean.split("\n")) {
            final var value = line.strip();
            if (value.isEmpty()) {
                continue;
            }
            if (lines.size() == 4) {
                lines.removeFirst();
            }
            lines.add(value.length() > LINE_CHARS ? value.substring(value.length() - LINE_CHARS) : value);
        }
        return List.copyOf(lines);
    }
}
