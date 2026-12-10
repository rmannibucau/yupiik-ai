/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations.
 */
package io.yupiik.ia.agent.tui;

import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/** Optional distribution UI composition, not a runtime or scheduler owner.
 * Only the selected distribution registers a bean. Listing pages must be model-free.
 * Page actions use the existing asynchronous pick/readLine/confirm primitives for forms and
 * return ordinary shell outcomes. Services must enforce caller capabilities, revisions and
 * idempotency; UI visibility is not authorization. Never infer termination from UI closure.
 */
public interface TuiUiContribution {
    String title();

    String welcome();

    List<Page> pages();

    /** Optional transient management pane. Replaces presentation only, never conversation/evidence.
     * A null value closes the pane and restores the unchanged conversation.
     */
    interface ManagementFrontend extends ShellFrontend {
        void management(String markdown);
    }

    record Page(String id, String label, Action action) {
        private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]*");

        public Page {
            if (id == null || !ID.matcher(id).matches() || label == null || label.isBlank() || action == null) {
                throw new IllegalArgumentException("Invalid management page");
            }
        }
    }

    @FunctionalInterface
    interface Action {
        CompletionStage<ShellOutcome> open(ShellEnv environment);
    }
}
