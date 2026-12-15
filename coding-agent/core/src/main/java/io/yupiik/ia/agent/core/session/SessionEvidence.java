/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Trusted, turn-bound persistence authority. Never constructed from provider metadata. */
public interface SessionEvidence {
    /** The callback owns exposure registration AND persistence, in that order, under its admission gate. */
    Consumer<SessionEntry> evidenceAppender(String session);

    /** Local per-turn debt only. This is not a sandbox, provider, child or remote-effects receipt. */
    TurnToolResources toolResources();

    /** Evidence histories must not fall through to a store-writing synthetic pairing repair. */
    static void requirePairedHistory(final List<Message> history) {
        final var pending = new HashSet<String>();
        if (history == null) {
            return;
        }
        for (final var message : history) {
            if ("tool".equals(message.role())) {
                if (!pending.remove(message.toolCallId())) {
                    throw new IllegalArgumentException("Evidence history has an unmatched tool result");
                }
                continue;
            }
            if (!pending.isEmpty()) {
                throw new IllegalArgumentException("Evidence history requires explicit tool-pair recovery");
            }
            if (message.toolCalls() != null) {
                for (final var call : message.toolCalls()) {
                    if (!"assistant".equals(message.role())
                            || call.id() == null
                            || call.id().isBlank()
                            || !pending.add(call.id())) {
                        throw new IllegalArgumentException("Evidence history has invalid tool-call identities");
                    }
                }
            }
        }
        if (!pending.isEmpty()) {
            throw new IllegalArgumentException("Evidence history requires explicit tool-pair recovery");
        }
    }

    /**
     * Keep protocol pairing intact while discarding provider-authored lineage, identity and reasoning.
     * The tool error bit is core-authored. Tool names/arguments are evidence, not authorization.
     */
    static SessionEntry protocolEntry(final SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        if (!(entry.content() instanceof String) || entry.event() != null) {
            throw new IllegalArgumentException("Evidence requires protocol text, not a session event");
        }
        final var calls = entry.toolCalls() == null ? List.<ToolCall>of() : List.copyOf(entry.toolCalls());
        if ("tool".equals(entry.role())) {
            if (!calls.isEmpty()
                    || entry.toolCallId() == null
                    || entry.toolCallId().isBlank()
                    || entry.name() == null
                    || entry.name().isBlank()) {
                throw new IllegalArgumentException("Tool evidence requires its exact call identity");
            }
        } else if (!("user".equals(entry.role()) || "assistant".equals(entry.role()))
                || entry.toolCallId() != null
                || entry.name() != null
                || ("user".equals(entry.role()) && !calls.isEmpty())) {
            throw new IllegalArgumentException("Unsupported evidence protocol role");
        }
        final var ids = new HashSet<String>();
        for (final var call : calls) {
            if (call.id() == null
                    || call.id().isBlank()
                    || !ids.add(call.id())
                    || call.function() == null
                    || call.function().name() == null
                    || call.function().name().isBlank()) {
                throw new IllegalArgumentException("Invalid assistant tool-call identity");
            }
        }
        return SessionEntry.of(
                entry.at(),
                entry.role(),
                entry.content(),
                calls.isEmpty() ? null : calls,
                entry.toolCallId(),
                entry.name(),
                "tool".equals(entry.role())
                                && entry.others() != null
                                && Boolean.TRUE.equals(entry.others().get("is_error"))
                        ? Map.of("is_error", true)
                        : null);
    }
}
