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
package io.yupiik.ia.agent.core.cli.prompt;

import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.core.wiring.HackStdIo;
import java.io.PrintStream;

/** Writes to borrowed explicit streams, bypassing stdio routing wrappers to avoid loops. */
final class RawPromptOutput implements PromptOutput {
    private final PrintStream out;
    private final PrintStream err;

    RawPromptOutput(final Stdout stdout, final Stderr stderr) {
        this.out = resolve(stdout.stream());
        this.err = resolve(stderr.stream());
    }

    @Override
    public boolean active() {
        return false;
    }

    @Override
    public void print(final String text) {
        out.print(text);
        out.flush();
    }

    @Override
    public void printErr(final String text) {
        err.print(text);
        err.flush();
    }

    private static PrintStream resolve(final PrintStream current) {
        return current instanceof HackStdIo.HijackedPrintStream hijacked ? hijacked.pristine() : current;
    }
}
