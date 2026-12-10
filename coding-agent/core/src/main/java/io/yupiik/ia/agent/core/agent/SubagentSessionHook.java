/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.agent;

import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Path;

/** Optional product boundary for real child execution, never result/delivery bookkeeping.
 * Implementations must not perform model calls. No hook means ordinary ephemeral child history.
 */
public interface SubagentSessionHook {
    /** Called after authority derivation and exact model resolution, before any child append/dispatch. */
    History open(Origin origin);

    record Origin(
            String parentSession,
            String session,
            String turn,
            Path workdir,
            ChatSettings settings,
            CanonicalKnowledgeAccess.Selection knowledge) {}

    interface History extends AutoCloseable {
        /** Exact append entry, before visibility in the child's in-memory history. Replacements are not evidence. */
        void append(SessionEntry entry);

        /** Always called, including failed/cancelled execution. Must not append synthetic results. */
        @Override
        void close();
    }
}
