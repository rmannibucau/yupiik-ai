/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.ia.agent.core.agent.TurnFailureExcerpt;
import io.yupiik.ia.agent.core.agent.TurnObservation.Failure;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Attempt-level diagnostics only. Never delivered to exporters or used for control decisions. */
record WorkerFailureFrame(Stage stage, Failure failure, List<String> excerpt) {
    static final byte TAG = -1;

    enum Stage {
        TURN,
        EXECUTION,
        COMPLETION
    }

    WorkerFailureFrame {
        if ((stage == Stage.TURN) != (failure != null)
                || (excerpt != null && TurnFailureExcerpt.validated(excerpt) == null)) {
            throw new IllegalArgumentException("Invalid worker diagnostic");
        }
        excerpt = excerpt == null ? List.of() : List.copyOf(excerpt);
    }

    byte[] encode() throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (final var out = new DataOutputStream(bytes)) {
            out.writeByte(TAG);
            out.writeUTF(stage.name());
            if (failure != null) {
                out.writeUTF(failure.name());
            }
            // Drop whole trailing frames rather than splitting a validated line.
            for (final var line : excerpt) {
                if (bytes.size() + 2 + line.length() > WorkerObservations.MAX_FRAME) {
                    break;
                }
                out.writeUTF(line);
            }
        }
        return bytes.toByteArray();
    }

    static WorkerFailureFrame decode(final byte[] bytes) throws IOException {
        try (final var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (bytes.length > WorkerObservations.MAX_FRAME || in.readByte() != TAG) {
                throw new IOException("Invalid diagnostic frame");
            }
            final var stage = Stage.valueOf(in.readUTF());
            final var failure = stage == Stage.TURN ? Failure.valueOf(in.readUTF()) : null;
            final var lines = new ArrayList<String>();
            while (in.available() > 0) {
                lines.add(in.readUTF());
            }
            return new WorkerFailureFrame(stage, failure, lines.isEmpty() ? null : lines);
        }
    }
}
