/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KnowledgePolicyTest {
    private final KnowledgePolicy.Destination a = new KnowledgePolicy.Destination("provider", "account-a/endpoint-a");
    private final KnowledgePolicy.Destination b = new KnowledgePolicy.Destination("provider", "account-b/endpoint-b");
    private final Instant now = Instant.ofEpochMilli(100);

    @Test
    void omittedModelCitationsCannotWidenExactDestinationIntersection() {
        final var broad = policy("global", "1", List.of(a, b), true, true, 1000);
        final var narrow = policy("sensitive-source", "2", List.of(a), true, true, 500);
        final var dependencies = Map.of("public", broad, "secret", narrow);
        final var citedPublicOnly = KnowledgePolicy.compose(dependencies, broad, Set.of("public"));
        assertEquals(citedPublicOnly, KnowledgePolicy.compose(dependencies, broad, Set.of()));
        assertTrue(citedPublicOnly.permits(a, KnowledgePolicy.Use.LEARN, now));
        assertFalse(citedPublicOnly.permits(b, KnowledgePolicy.Use.LEARN, now));
        assertEquals(Instant.ofEpochMilli(500), citedPublicOnly.retainUntil());
        assertFalse(citedPublicOnly.permits(a, KnowledgePolicy.Use.REUSE, Instant.ofEpochMilli(500)));
        assertThrows(
                IllegalArgumentException.class, () -> KnowledgePolicy.compose(dependencies, broad, Set.of("invented")));
    }

    @Test
    void samePolicyAndRevisionDoNotUnionDifferentDestinationGrants() {
        final var left = policy("same", "1", List.of(a), true, true, 1000);
        final var right = policy("same", "1", List.of(b), true, true, 1000);
        final var derived = KnowledgePolicy.compose(Map.of("left", left), right, Set.of("left"));
        assertEquals(2, derived.bindings().size());
        assertFalse(derived.permits(a, KnowledgePolicy.Use.REUSE, now));
        assertFalse(derived.permits(b, KnowledgePolicy.Use.REUSE, now));
    }

    @Test
    void destinationIdentityIsAnAtomicBindingNotACartesianProductOrWildcard() {
        final var policy = policy("p", "1", List.of(a, b), true, true, 1000);
        assertFalse(policy.permits(
                new KnowledgePolicy.Destination("provider", "account-a/endpoint-b"), KnowledgePolicy.Use.REUSE, now));
        assertFalse(policy.permits(
                new KnowledgePolicy.Destination("integration", a.identity()), KnowledgePolicy.Use.REUSE, now));
        assertFalse(policy.permits(new KnowledgePolicy.Destination("provider", "*"), KnowledgePolicy.Use.REUSE, now));
    }

    @Test
    void learningDenialsAndTaskExceptionsDoNotPropagateAsReusableGrants() {
        final var broad = policy("global", "1", List.of(a, b), true, true, 1000);
        final var exceptionOnly = policy("source", "1", List.of(a), true, false, 1000);
        final var derived = KnowledgePolicy.compose(Map.of("uncited-exception-output", exceptionOnly), broad, Set.of());
        assertFalse(derived.permits(a, KnowledgePolicy.Use.LEARN, now));
        assertFalse(derived.permits(a, KnowledgePolicy.Use.REUSE, now));
        final var noLearning = KnowledgePolicy.compose(
                Map.of("source", policy("p", "1", List.of(a), false, true, 1000)), broad, Set.of());
        assertFalse(noLearning.permits(a, KnowledgePolicy.Use.LEARN, now));
        assertTrue(noLearning.permits(a, KnowledgePolicy.Use.REUSE, now));
    }

    @Test
    void policyRevisionAndRuntimeCeilingsRemainExactAndOrderIndependent() {
        final var old = policy("p", "1", List.of(a), true, true, 1000);
        final var changed = policy("p", "2", List.of(b), true, true, 1000);
        final var composed = KnowledgePolicy.compose(Map.of("old", old), changed, Set.of());
        assertNotEquals(old, changed);
        assertEquals(composed, KnowledgePolicy.compose(Map.of("new", changed), old, Set.of()));
        assertFalse(composed.permits(a, KnowledgePolicy.Use.REUSE, now));
    }

    @Test
    void emptyDestinationsDenyAllAndCollectionsAreOwnedAndBounded() {
        final var destinations = new ArrayList<>(List.of(a));
        final var binding = new KnowledgePolicy.Binding("p", "1", destinations, true, true, 1000);
        destinations.clear();
        final var bindings = new ArrayList<>(List.of(binding));
        final var policy = new KnowledgePolicy(bindings);
        bindings.clear();
        assertTrue(policy.permits(a, KnowledgePolicy.Use.REUSE, now));
        assertThrows(
                UnsupportedOperationException.class, () -> policy.bindings().clear());
        assertThrows(
                UnsupportedOperationException.class,
                () -> binding.destinations().clear());
        assertFalse(policy("p", "1", List.of(), true, true, 1000).permits(a, KnowledgePolicy.Use.LEARN, now));
        assertThrows(IllegalArgumentException.class, () -> new KnowledgePolicy(List.of()));
        assertThrows(
                IllegalArgumentException.class, () -> new KnowledgePolicy.Destination("provider", "bad\nidentity"));
        assertThrows(IllegalArgumentException.class, () -> policy("p", "1", List.of(a), true, true, -1));
    }

    private KnowledgePolicy policy(
            final String id,
            final String revision,
            final List<KnowledgePolicy.Destination> destinations,
            final boolean learning,
            final boolean reusable,
            final long expiry) {
        return new KnowledgePolicy(
                List.of(new KnowledgePolicy.Binding(id, revision, destinations, learning, reusable, expiry)));
    }
}
