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
package io.yupiik.ia.agent.core.security;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Per-session provenance vault: the {@code Map<fake, real>} of every format-preserving replacement
 * the redactor emitted, plus the reverse real -> fake lookup so the same real value maps to the same
 * fake within a session. Inbound, only fake strings present here are restored, so a model-invented
 * token-shaped value passes through untouched (Swival's provenance model).
 *
 * <p>Ephemeral by design: the mappings live in memory only, keyed by session id, and are bounded to
 * {@link #MAX_ENTRIES_PER_SESSION} per session. Nothing is persisted; local storage keeps the fake
 * (never the raw value) so at-rest history holds no plaintext secret.</p>
 */
@ApplicationScoped
public class SecretVault {

    /** Upper bound on retained fake->real mappings per session (guards runaway conversations). */
    public static final int MAX_ENTRIES_PER_SESSION = 4_096;

    private final ConcurrentHashMap<String, BoundedMap> bySession = new ConcurrentHashMap<>();

    /** Remembers a replacement only when its owning session has an explicit identity. */
    public void record(final String sessionId, final String fake, final String real) {
        if (!identified(sessionId) || fake == null || real == null || fake.equals(real)) {
            return;
        }
        bySession.compute(sessionId, (_, existing) -> {
            final var map = existing == null ? new BoundedMap() : existing;
            map.record(fake, real);
            return map;
        });
    }

    public String realOf(final String sessionId, final String fake) {
        final var map = identified(sessionId) ? bySession.get(sessionId) : null;
        return map == null || fake == null ? null : map.lookup(fake, false);
    }

    public String fakeOf(final String sessionId, final String real) {
        final var map = identified(sessionId) ? bySession.get(sessionId) : null;
        return map == null || real == null ? null : map.lookup(real, true);
    }

    public int count(final String sessionId) {
        final var map = identified(sessionId) ? bySession.get(sessionId) : null;
        return map == null ? 0 : map.snapshot().size();
    }

    /** Iterates an immutable snapshot, longest fake first; callbacks never hold a vault lock. */
    public void forEachFake(final String sessionId, final BiConsumer<String, String> consumer) {
        final var map = identified(sessionId) ? bySession.get(sessionId) : null;
        if (map != null) {
            map.snapshot().stream()
                    .sorted(Comparator.comparingInt(
                                    (Map.Entry<String, String> e) -> e.getKey().length())
                            .reversed())
                    .forEach(e -> consumer.accept(e.getKey(), e.getValue()));
        }
    }

    /**
     * Explicitly authorizes the child to restore parent placeholders present in the inherited history.
     * Copies mappings, never aliases the parent's ownership or imports unrelated ancestor secrets.
     * Call only when passing that history to the child, before starting child execution.
     */
    public void inheritHistory(final String parentSessionId, final String childSessionId, final String history) {
        if (!identified(parentSessionId)
                || !identified(childSessionId)
                || parentSessionId.equals(childSessionId)
                || history == null
                || history.isEmpty()) {
            return;
        }
        forEachFake(parentSessionId, (fake, real) -> {
            if (history.contains(fake)) {
                record(childSessionId, fake, real);
            }
        });
    }

    /** Drops this session's mappings only. */
    public void clear(final String sessionId) {
        if (identified(sessionId)) {
            bySession.remove(sessionId);
        }
    }

    private static boolean identified(final String sessionId) {
        return sessionId != null && !sessionId.isBlank();
    }

    /** Bounded insertion-ordered bidirectional map, protected for reads as well as writes. */
    private static final class BoundedMap {
        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<String, String> fakeToReal = new LinkedHashMap<>();
        private final Map<String, String> realToFake = new LinkedHashMap<>();

        private String lookup(final String value, final boolean reverse) {
            lock.lock();
            try {
                return (reverse ? realToFake : fakeToReal).get(value);
            } finally {
                lock.unlock();
            }
        }

        private List<Map.Entry<String, String>> snapshot() {
            lock.lock();
            try {
                return fakeToReal.entrySet().stream()
                        .map(e -> Map.entry(e.getKey(), e.getValue()))
                        .toList();
            } finally {
                lock.unlock();
            }
        }

        private void record(final String fake, final String real) {
            lock.lock();
            try {
                final var existing = fakeToReal.putIfAbsent(fake, real);
                if (existing == null) {
                    realToFake.putIfAbsent(real, fake);
                }
                while (fakeToReal.size() > MAX_ENTRIES_PER_SESSION) {
                    final var eldest = fakeToReal.keySet().iterator().next();
                    final var removed = fakeToReal.remove(eldest);
                    realToFake.remove(removed, eldest);
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
