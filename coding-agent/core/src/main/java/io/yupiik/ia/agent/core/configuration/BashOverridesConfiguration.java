/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/**
 * In-process, 1:1 reimplementation of a safe subset of read-only bash survey commands (cat, ls, head,
 * tail, echo, pwd, cd, sed range-print, wc, grep/find/rg via the dedicated search tools). When enabled,
 * {@code BashTool} recognizes a command made only of supported segments chained by {@code &&} or {@code ;}
 * (no pipe, no substitution, no write redirect, paths inside the project) and runs it through these Java
 * reimplementations instead of spawning a real shell (bash when available, /bin/sh otherwise): output is
 * byte-faithful to the real command, the only permitted deviation being cap/truncation. Anything not
 * confidently recognized falls back to the real shell.
 */
@JsonModel
public record BashOverridesConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Run supported read-only commands directly inside YCA. On by default. Turn off to send every `bash` tool call "
                                + "to the shell.")
        boolean enabled,

        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum output characters per command run directly inside YCA. `0` (default) uses `yca.tools.maxOutputChars`.")
        int maxOutputChars,

        @Property(
                defaultValue =
                        "java.util.List.of(\"cat\",\"ls\",\"head\",\"tail\",\"echo\",\"pwd\",\"cd\",\"sed\",\"wc\",\"grep\",\"find\",\"rg\")",
                documentation =
                        "Command names eligible to run directly inside YCA. Defaults to `cat`, `ls`, `head`, `tail`, `echo`, `pwd`, "
                                + "`cd`, `sed`, `wc`, `grep`, `find`, and `rg`. Other commands, unsupported options, pipes, and substitutions go "
                                + "through the shell instead.")
        List<String> commands) {

    public boolean keeps(final String name) {
        return enabled && (commands == null || commands.isEmpty() || commands.contains(name));
    }
}
