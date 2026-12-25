/*
 * Copyright (c) 2026 - Yupiik SAS - https://www.yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.yca;

import io.yupiik.fusion.framework.api.main.CliLauncher;

public final class NativeLauncher {
    private NativeLauncher() {}

    public static void main(final String[] args) {
        // Some GraalVM 25 releases set this to an empty string, which the JDK interprets as the current directory.
        // Clear it before Fusion's service lookup so it does not scan the Maven output directory for modules.
        if ("".equals(System.getProperty("jdk.module.path"))) {
            System.clearProperty("jdk.module.path");
        }
        CliLauncher.main(args);
    }
}
