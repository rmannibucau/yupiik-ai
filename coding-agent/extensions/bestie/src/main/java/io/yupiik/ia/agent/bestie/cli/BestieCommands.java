/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.main.Args;

/** Invocation identity only; never grants work or provider authority. */
public final class BestieCommands {
    private BestieCommands() {}

    public static boolean isWorker(final Args invocation) {
        final var values = invocation.args();
        for (int index = 1; index < values.size(); index++) {
            if ("bestie".equals(values.get(index - 1)) && "worker".equals(values.get(index))) {
                return true;
            }
        }
        return false;
    }
}
