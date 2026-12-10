/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.worker;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Map;

/** No executable paths, environment or controller exception prose cross this boundary. */
public final class WorkerCustomToolProtocol {
    public static final int MAX_ARGUMENT_BYTES = 64 * 1024;
    public static final int MAX_RESULT_BYTES = 64 * 1024;

    private WorkerCustomToolProtocol() {}

    @JsonModel
    public record Invocation(String id, String name, String revision, Map<String, Object> arguments) {}

    @JsonModel
    public record Result(String output, String code, Integer exitCode, boolean success, String invocationId) {
        public Result(final String output, final String code, final Integer exitCode) {
            this(output, code, exitCode, code == null && output != null, null);
        }

        public static Result failure(final String code) {
            return new Result(null, code, null);
        }
    }
}
