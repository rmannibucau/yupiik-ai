/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.io;

import java.io.PrintStream;
import java.util.Objects;

/** Borrowed application diagnostics. Consumers must not close the stream. */
public record Stderr(PrintStream stream) {
    public Stderr {
        Objects.requireNonNull(stream);
    }
}
