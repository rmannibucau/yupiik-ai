/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.shell.slash.CompletionEngine;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;

/**
 * Explicit product-owned session lifecycle for the full-screen command. This replaces, rather
 * than decorates, its ordinary runtime, slash dispatch, history replay and startup prompts.
 * The UI never owns the supplied session's runtime or infers termination from agent events.
 */
@FunctionalInterface
public interface TuiSessionLifecycle {
    /** Model-free view construction. The environment contains no ordinary runtime. */
    Session newSession(ShellEnv view);

    interface Session extends AutoCloseable {
        /** Called once per explicit input, on the input thread; never queued or replayed. */
        CompletionStage<ShellOutcome> submit(String input, BooleanSupplier cancelled);

        /** Local composer suggestions only; never resolve routes or start a runtime. */
        default CompletionEngine.Suggestion complete(final String line, final int cursor) {
            return CompletionEngine.Suggestion.none();
        }

        /** Explicit product auxiliary path. Unsupported products fail closed, never use the ordinary backend. */
        default CompletionStage<BtwAnswerer.BtwAnswer> askBtw(final String question, final BooleanSupplier cancelled) {
            return CompletableFuture.failedStage(new UnsupportedOperationException("Product BTW is unavailable"));
        }

        /** Model-free display snapshot. Must not expose secrets or perform provider discovery. */
        List<String> status();

        /** Must release ownership through the product authority, including drainage verification. */
        @Override
        void close();
    }
}
