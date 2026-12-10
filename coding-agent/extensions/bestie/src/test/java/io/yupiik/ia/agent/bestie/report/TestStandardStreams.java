/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

/** Instance-owned output, also usable as overrides in the actual application bootstrap. */
public final class TestStandardStreams implements FusionModule, AutoCloseable {
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final ByteArrayOutputStream error = new ByteArrayOutputStream();
    private final Stdout stdout = new Stdout(new PrintStream(output, true, StandardCharsets.UTF_8));
    private final Stderr stderr = new Stderr(new PrintStream(error, true, StandardCharsets.UTF_8));

    public Stdout stdout() {
        return stdout;
    }

    public Stderr stderr() {
        return stderr;
    }

    public String output() {
        return output.toString(StandardCharsets.UTF_8);
    }

    public String error() {
        return error.toString(StandardCharsets.UTF_8);
    }

    public void reset() {
        output.reset();
        error.reset();
    }

    public String capture(final Runnable action) {
        reset();
        action.run();
        return output();
    }

    @Override
    public Stream<FusionBean<?>> beans() {
        return Stream.of(override(Stdout.class, stdout), override(Stderr.class, stderr));
    }

    private <T> FusionBean<T> override(final Class<T> type, final T value) {
        return new ProvidedInstanceBean<>(DefaultScoped.class, type, () -> value) {
            @Override
            public int priority() {
                return 10_000;
            }
        };
    }

    @Override
    public void close() {
        stdout.stream().close();
        stderr.stream().close();
    }
}
