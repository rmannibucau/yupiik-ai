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
package io.yupiik.ia.agent.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.llm.Message;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class InMemorySessionStoreTest {
    private final InMemorySessionStore store = new InMemorySessionStore(Clock.systemUTC());

    @Test
    void defaultTitleApiIsOptionalAndHasNoFallback() {
        final SessionStore unsupported = new SessionStore() {};
        unsupported.title("missing", "Ignored");
        assertFalse(unsupported.titleIfAbsent("missing", "Ignored"));
        assertEquals("", unsupported.title("missing"));
    }

    @Test
    void titleIfAbsentRejectsBlankPresentAndDeletedSessions() {
        final var id = store.create();
        assertFalse(store.titleIfAbsent(id, null));
        assertFalse(store.titleIfAbsent(id, " \n\t"));
        assertEquals("", store.title(id));
        assertTrue(store.titleIfAbsent(id, "Generated title"));
        assertFalse(store.titleIfAbsent(id, "Another generated title"));
        assertEquals("Generated title", store.title(id));
        store.title(id, "Manual title");
        assertFalse(store.titleIfAbsent(id, "Late generated title"));
        assertFalse(store.titleIfAbsent(id, " "));
        assertEquals("Manual title", store.title(id));
        store.title(id, null);
        assertTrue(store.titleIfAbsent(id, "After clearing"));
        store.delete(id);
        assertFalse(store.titleIfAbsent(id, "After deletion"));
        assertFalse(store.titleIfAbsent("missing", "Missing title"));
        assertEquals("", store.title(id));
        assertTrue(store.listIds().isEmpty());
    }

    @Test
    void concurrentTitleIfAbsentHasOneWinner() throws Exception {
        final var id = store.create();
        final var start = new CountDownLatch(1);
        try (final var executor = Executors.newFixedThreadPool(2)) {
            final var results = List.of(
                    executor.submit(() -> {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        return store.titleIfAbsent(id, "First");
                    }),
                    executor.submit(() -> {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        return store.titleIfAbsent(id, "Second");
                    }));
            start.countDown();
            final var first = results.getFirst().get(5, TimeUnit.SECONDS);
            final var second = results.getLast().get(5, TimeUnit.SECONDS);
            assertEquals(1, (first ? 1 : 0) + (second ? 1 : 0));
            assertEquals(first ? "First" : "Second", store.title(id));
        }
    }

    @Test
    void explicitTitleSurvivesCompactionAndCanBeCleared() {
        final var id = store.create();
        store.append(id, SessionEntry.of(1, "user", "First line\nSecond line", null, null));
        assertEquals("", store.title(id));
        assertEquals("First line", store.summary(id));

        store.title(id, "Generated title");
        assertEquals("Generated title", store.title(id));
        assertEquals("Generated title", store.summary(id));
        assertEquals(1, store.count(id));
        assertEquals("First line\nSecond line", store.load(id).getFirst().content());

        store.replace(id, List.of(Message.user("<compacted-context>Earlier history</compacted-context>")));
        assertEquals("Generated title", store.title(id));
        assertEquals("Generated title", store.summary(id));

        store.title(id, "Manual title");
        assertEquals("Manual title", store.summary(id));
        store.title(id, "  ");
        assertEquals("", store.title(id));
        assertEquals("", store.summary(id));
        store.replace(id, List.of(Message.user("New prompt\nDetails")));
        assertEquals("New prompt", store.summary(id));
        store.title(id, "Another title");
        store.title(id, null);
        assertEquals("", store.title(id));
        assertEquals("New prompt", store.summary(id));
    }

    @Test
    void lateTitleWritesDoNotRecreateDeletedOrClearedSessions() {
        final var id = store.create();
        store.title(id, "Original");
        store.delete(id);
        store.title(id, "Late result");
        store.title("missing", "Missing result");
        assertEquals("", store.title(id));
        assertEquals("", store.summary(id));
        assertTrue(store.listIds().isEmpty());

        final var cleared = store.create();
        store.title(cleared, "Cleared title");
        store.clear();
        store.title(cleared, "Late result");
        assertEquals("", store.title(cleared));
        assertTrue(store.listIds().isEmpty());
    }

    @Test
    void createAppendLoadReplaceAndDelete() {
        final var id = store.create();
        assertFalse(id.isBlank());

        store.append(id, SessionEntry.of(1, "user", "hello", null, null));
        store.append(id, SessionEntry.of(2, "assistant", "hi", null, null));
        assertEquals(2, store.load(id).size());
        assertEquals(2, store.size(id));

        store.replace(id, List.of(Message.user("only")));
        assertEquals(1, store.load(id).size());

        store.delete(id);
        assertTrue(store.load(id).isEmpty());
    }

    @Test
    void isEmptyOnlyForNoOrSingleUserMessage() {
        final var id = store.create();
        assertTrue(store.isEmpty(id));

        store.append(id, SessionEntry.of(1, "user", "prompt", null, null));
        assertTrue(store.isEmpty(id));

        store.append(id, SessionEntry.of(2, "assistant", "reply", null, null));
        assertFalse(store.isEmpty(id));
    }

    @Test
    void summaryUsesFirstUserPrompt() {
        final var id = store.create();
        store.append(id, SessionEntry.of(1, "system", "system prompt", null, null));
        store.append(id, SessionEntry.of(2, "user", "  first real prompt  ", null, null));
        store.append(id, SessionEntry.of(3, "user", "second prompt", null, null));
        assertEquals("first real prompt", store.summary(id));
    }

    @Test
    void summarySkipsSubagentDeliveries() {
        for (final var delivery : List.of(
                "<subagent sessionID=\"child\" state=\"completed\" description=\"review\">\nDone\n</subagent>",
                "<subagent sessionID=\"child\" state=\"completed\" description=\"review\">")) {
            final var id = store.create();
            store.replace(
                    id,
                    List.of(
                            Message.user("<compacted-context>Earlier history</compacted-context>"),
                            Message.user("<pruned-context>Earlier history</pruned-context>"),
                            Message.user(delivery)));
            assertEquals("", store.summary(id));

            store.append(
                    id,
                    SessionEntry.of(
                            4, "user", "Explain the <subagent sessionID=\"child\"> marker\nMore detail", null, null));
            assertEquals("Explain the <subagent sessionID=\"child\"> marker", store.summary(id));
        }
    }

    @Test
    void concurrentAppendsToDifferentSessionsAreIsolated() throws Exception {
        final var threads = 8;
        final var appendsPerSession = 100;
        final var executor = Executors.newFixedThreadPool(threads);
        final var done = new CountDownLatch(threads);
        final var error = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                final var sessionId = store.create();
                executor.submit(() -> {
                    try {
                        for (int j = 0; j < appendsPerSession; j++) {
                            store.append(sessionId, SessionEntry.of(j, "user", "m" + j, null, null));
                        }
                        if (store.size(sessionId) != appendsPerSession) {
                            error.incrementAndGet();
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(0, error.get());
            assertEquals(threads, store.listIds().size());
        } finally {
            executor.shutdownNow();
        }
    }
}
