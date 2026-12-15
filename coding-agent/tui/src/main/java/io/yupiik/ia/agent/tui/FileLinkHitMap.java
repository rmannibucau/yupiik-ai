/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.tui;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.text.CharWidth;
import io.yupiik.ia.agent.core.shell.links.LocalFileLink;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Immutable screen-coordinate targets copied from the final, unhighlighted frame. */
public final class FileLinkHitMap {
    public static final FileLinkHitMap EMPTY = new FileLinkHitMap(Map.of());

    private final Map<Long, LocalFileLink> targets;

    private FileLinkHitMap(final Map<Long, LocalFileLink> targets) {
        this.targets = Map.copyOf(targets);
    }

    public static FileLinkHitMap snapshot(final Buffer buffer) {
        final var targets = new HashMap<Long, LocalFileLink>();
        final var area = buffer.area();
        for (var y = area.y(); y < area.bottom(); y++) {
            for (var x = area.x(); x < area.right(); x++) {
                final var cell = buffer.get(x, y);
                var target = cell.style().extension(LocalFileLink.class).orElse(null);
                // TamboUI continuation cells have an empty style. Only inherit from an
                // actual wide glyph, never from an arbitrary preceding link/blank cell.
                if (target == null && cell.isContinuation() && x > area.x()) {
                    final var previous = buffer.get(x - 1, y);
                    if (CharWidth.of(previous.symbol()) == 2) {
                        target = previous.style().extension(LocalFileLink.class).orElse(null);
                    }
                }
                if (target != null) {
                    targets.put(key(x, y), target);
                }
            }
        }
        return targets.isEmpty() ? EMPTY : new FileLinkHitMap(targets);
    }

    public Optional<LocalFileLink> at(final int x, final int y) {
        return Optional.ofNullable(targets.get(key(x, y)));
    }

    private static long key(final int x, final int y) {
        return ((long) y << 32) | (x & 0xffffffffL);
    }
}
