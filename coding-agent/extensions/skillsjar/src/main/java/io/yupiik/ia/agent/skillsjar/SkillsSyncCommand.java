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
package io.yupiik.ia.agent.skillsjar;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.io.Stdout;
import java.io.IOException;
import java.io.UncheckedIOException;

@DefaultScoped
@Command(
        name = {"skills", "sync"},
        description = "Resolve and validate this project's explicitly declared SkillsJars.")
public class SkillsSyncCommand implements Runnable {
    private final CodingAgentConfiguration configuration;
    private final ProjectSkillJars jars;
    private final Stdout stdout;

    public SkillsSyncCommand(
            final Options options,
            final CodingAgentConfiguration configuration,
            final ProjectSkillJars jars,
            final Stdout stdout) {
        this.configuration = configuration;
        this.jars = jars;
        this.stdout = stdout;
    }

    @RootConfiguration("skills-sync")
    public record Options() {}

    @Override
    public void run() {
        try {
            stdout.stream()
                    .println("Resolved SkillsJar entries: "
                            + jars.sync(configuration, configuration.resolveWorkingDir()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("SkillsJar sync interrupted", e);
        } catch (final IOException e) {
            throw new UncheckedIOException("SkillsJar sync failed: " + e.getMessage(), e);
        }
    }
}
