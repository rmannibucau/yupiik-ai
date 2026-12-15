/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.InMemorySessionStore;
import io.yupiik.ia.agent.core.session.SessionMetadata;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;

class BestieForegroundPresetsTest {
    @Test
    void restoresSavedRouteWithoutDispatchAndExplicitSelectionWins() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var id = store.create();
        final var first = new ChatSettings("p", "m", null, null);
        BestieForegroundPresets.persist(store, id, first);
        assertEquals(first, BestieForegroundPresets.resolve(store, id, null, null));
        assertEquals(
                new ChatSettings("p", "new-model", null, null),
                BestieForegroundPresets.resolve(store, id, null, "new-model"));
        assertEquals(new ChatSettings("q", "n", null, null), BestieForegroundPresets.resolve(store, id, "q", "n"));
        assertEquals("m", store.metadata(id).model(), "Inspection must not persist overrides");
    }

    @Test
    void providerChangeCannotInheritModelAndMissingRoutesNeverFallback() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var id = store.create();
        BestieForegroundPresets.persist(store, id, new ChatSettings("p", "m", null, null));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.resolve(store, id, "q", null));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.resolve(store, null, null, null));
        assertThrows(
                IllegalArgumentException.class, () -> BestieForegroundPresets.resolve(store, "missing", null, null));
    }

    @Test
    void unsupportedStoredFieldsAreNotSilentlyDropped() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var id = store.create();
        store.metadata(id, new SessionMetadata(1, "p", "m", null, List.of(), null, "BUILD", null));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.resolve(store, id, null, null));
        assertThrows(IllegalArgumentException.class, () -> BestieForegroundPresets.resolve(store, id, "p", "m"));
    }

    @Test
    void explicitThenSavedThenDistributionDefaultRoutePrecedence() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        final var defaults = new ChatSettings("default", "default-model", null, null);
        assertEquals(defaults, BestieForegroundPresets.resolve(store, null, null, null, defaults));
        assertEquals(
                new ChatSettings("default", "explicit-model", null, null),
                BestieForegroundPresets.resolve(store, null, null, "explicit-model", defaults));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundPresets.resolve(store, null, "other", null, defaults));
        final var id = store.create();
        final var saved = new ChatSettings("saved", "saved-model", null, null);
        BestieForegroundPresets.persist(store, id, saved);
        assertEquals(saved, BestieForegroundPresets.resolve(store, id, null, null, defaults));
        assertEquals(
                new ChatSettings("explicit", "explicit-model", null, null),
                BestieForegroundPresets.resolve(store, id, "explicit", "explicit-model", defaults));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundPresets.resolve(store, id, "default", null, defaults));
    }

    @Test
    void persistenceCannotResurrectDeletedSessionOrAcceptUnqualifiedOverrides() {
        final var store = new InMemorySessionStore(Clock.systemUTC());
        assertThrows(
                IllegalStateException.class,
                () -> BestieForegroundPresets.persist(store, "missing", new ChatSettings("p", "m", null, null)));
        assertNull(store.metadata("missing"));
        assertThrows(
                IllegalArgumentException.class,
                () -> BestieForegroundPresets.persist(
                        store, store.create(), new ChatSettings("p", "m", "variant", null)));
    }
}
