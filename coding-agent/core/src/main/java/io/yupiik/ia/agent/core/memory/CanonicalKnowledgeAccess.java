/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.memory;

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Optional product-owned canonical backend. Unregistered coding configurations retain legacy behavior. */
public final class CanonicalKnowledgeAccess {
    private static final Map<CodingAgentConfiguration, Supplier<Access>> BACKENDS = new IdentityHashMap<>();

    private CanonicalKnowledgeAccess() {}

    /** Install before creating runtimes; close only after all their tools and children have drained. */
    public static Registration install(final CodingAgentConfiguration configuration, final Supplier<Access> resolver) {
        Objects.requireNonNull(configuration);
        Objects.requireNonNull(resolver);
        synchronized (BACKENDS) {
            if (BACKENDS.containsKey(configuration)) {
                throw new IllegalStateException("Canonical backend already installed");
            }
            BACKENDS.put(configuration, resolver);
        }
        return () -> {
            synchronized (BACKENDS) {
                BACKENDS.remove(configuration, resolver);
            }
        };
    }

    /** A registered backend with no session scope fails closed, never falls back to files. */
    public static Access resolve(final CodingAgentConfiguration configuration) {
        final Supplier<Access> resolver;
        synchronized (BACKENDS) {
            resolver = BACKENDS.get(configuration);
        }
        if (resolver == null) {
            return null;
        }
        return Objects.requireNonNull(resolver.get(), "Canonical knowledge scope is missing");
    }

    /** Capture once before publishing a runtime, never on an executor worker. */
    public static Selection capture(final CodingAgentConfiguration configuration) {
        final var access = resolve(configuration);
        return access == null ? Selection.legacy() : Selection.canonicalRequired(access);
    }

    /** Guard for unmigrated background producers; does not resolve session authority. */
    public static boolean installed(final CodingAgentConfiguration configuration) {
        synchronized (BACKENDS) {
            return BACKENDS.containsKey(configuration);
        }
    }

    /** Immutable runtime pin. A canonical selection can never represent missing authority. */
    public record Selection(boolean canonicalRequired, Access access) {
        public Selection {
            if (canonicalRequired) {
                Objects.requireNonNull(access, "Canonical knowledge access is required");
            } else if (access != null) {
                throw new IllegalArgumentException("Legacy selection cannot carry canonical access");
            }
        }

        public static Selection legacy() {
            return new Selection(false, null);
        }

        public static Selection canonicalRequired(final Access access) {
            return new Selection(true, access);
        }

        public Selection child(final String session, final String turn, final String policy) {
            return canonicalRequired ? canonicalRequired(access.child(session, turn, policy)) : this;
        }

        /** Derive before asynchronous submission; never replace this runtime's content pin. */
        public Turn turn(final String session, final String turn) {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(turn, "turn");
            if (session.isBlank() || turn.isBlank()) {
                throw new IllegalArgumentException("Session and turn identities must not be blank");
            }
            checkActive();
            return new Turn(
                    this, session, turn, canonicalRequired ? canonicalRequired(access.turn(session, turn)) : this);
        }

        public void checkActive() {
            if (canonicalRequired) {
                access.checkActive();
            }
        }
    }

    /**
     * Explicit foreground authority, separate from cached runtime content.
     * Only its runtime pin can derive it; opaque identifiers confer no authorization themselves.
     * Owners must submit unrelated prompts (including resumes) with separate identities.
     */
    public static final class Turn {
        private final Selection runtime;
        private final String session;
        private final String id;
        private final Selection selection;

        private Turn(final Selection runtime, final String session, final String id, final Selection selection) {
            this.runtime = runtime;
            this.session = session;
            this.id = id;
            this.selection = selection;
        }

        public String session() {
            return session;
        }

        public String id() {
            return id;
        }

        public Selection selection() {
            return selection;
        }

        /** Reject cross-runtime/session use even when pins happen to compare equal. */
        public void check(final Selection runtime, final String session) {
            if (this.runtime != runtime || !this.session.equals(session)) {
                throw new IllegalArgumentException("Canonical turn belongs to a different runtime or session");
            }
            runtime.checkActive();
            selection.checkActive();
        }
    }
    /** Removing an in-memory binding performs no blocking or checked-exception-producing work. */
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }

    /** Immutable, thread-safe authority bound by its owner before runtime publication. */
    public interface Access {
        /** Foreground owners can prohibit legacy overloads which have no per-turn capability. */
        default boolean requiresExplicitTurn() {
            return false;
        }

        /** Optional trusted plain-conversation persistence boundary. Null retains ordinary persistence. */
        default Consumer<SessionEntry> conversationAppender(final String session) {
            return null;
        }

        /** Product-owned destination fence, called before selection changes and provider dispatch. */
        default void checkRoute(final ChatSettings settings) {}

        /**
         * Derive authority for one explicit foreground turn, without changing the content snapshot.
         * Implementations must validate the identity and must not copy protected human-remember
         * privileges from a different turn. Unsupported derivation fails closed.
         */
        default Access turn(final String session, final String turn) {
            throw new UnsupportedOperationException("Canonical foreground turn authority cannot be derived");
        }

        /** Revalidate retained content before using cached prompts or dispatching more work. */
        default void checkActive() {
            throw new UnsupportedOperationException("Canonical snapshot authorization cannot be revalidated");
        }

        /**
         * Derive an independently pinned child authority, no broader than this access.
         * Implementations must not delegate protected human-write authority automatically.
         * Session, turn and policy are opaque product-owned identifiers, not core authorization claims.
         * Unsupported derivation denies delegation rather than reusing the parent access.
         */
        default Access child(final String session, final String turn, final String policy) {
            throw new UnsupportedOperationException("Canonical child authority cannot be derived");
        }

        String memory(boolean global, Path workdir);

        String write(boolean global, String fact, Path workdir);

        /** Optional product-owned capability from this pin; decorators must retain its authorization boundary. */
        default <T> T extension(final Class<T> type) {
            return null;
        }
    }
}
