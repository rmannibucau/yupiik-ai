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

@JsonModel
public record BashPermissionsConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.CommandPermissionConfiguration.defaultRules()",
                documentation =
                        "Rules for commands run by the `bash` tool. A rule matches the start of a command and can exclude options such "
                                + "as `sed -i`. A matching `all` (`yolo`) rule allows the command without prompting; otherwise normal permission "
                                + "checks apply. Every segment of a compound command must be allowed to skip the prompt.")
        List<CommandPermissionConfiguration> rules,

        @Property(
                defaultValue =
                        "\"Plan-mode bash is limited to read-only command families (git status, git diff, git log, git show, ls, cat, grep, head, tail, unzip -l, jar tf, tar tf, ...); commands that mutate repository state such as git add are denied.\"",
                documentation =
                        "Short explanation of read-only shell commands included in plan-mode instructions. The default names examples "
                                + "such as `git status`, `ls`, and `grep`. This text does not enforce permissions; `rules` does. Leave blank to "
                                + "omit the explanation.")
        String readOnlyPromptHints,

        @Property(
                defaultValue = "1024",
                documentation =
                        "Maximum number of cached rule sets that combine configured rules with session overrides. Defaults to 1,024; "
                                + "YCA clears the combined cache when it reaches the limit and rebuilds entries as needed. The configured rules "
                                + "do not count toward this cap.")
        int maxCombined,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.BashPermissionsConfiguration.defaultShellRules()",
                documentation = "Additional shell plumbing rules, applied alongside the configured command rules.")
        List<CommandPermissionConfiguration> shellRules,

        @Property(
                defaultValue =
                        "io.yupiik.ia.agent.core.configuration.BashPermissionsConfiguration.defaultWrapperExclusions()",
                documentation = "Executable basenames excluded from delegation and exploration coverage.")
        List<String> wrapperExclusions,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.CommandPermissionConfiguration.defaultRules()",
                documentation =
                        "Fallback rules available only inside command substitutions, in addition to effective rules. An empty list removes the fallback.")
        List<CommandPermissionConfiguration> substitutionRules,

        @Property(
                defaultValue = "java.util.List.of(\"2>/dev/null\", \">/dev/null\", \"2>&1\")",
                documentation = "Exact shell redirections tolerated during Bash rule evaluation.")
        List<String> toleratedRedirects) {
    public BashPermissionsConfiguration(
            final List<CommandPermissionConfiguration> rules, final String readOnlyPromptHints, final int maxCombined) {
        this(rules, readOnlyPromptHints, maxCombined, null, null, null, null);
    }

    public BashPermissionsConfiguration {
        shellRules = shellRules == null ? defaultShellRules() : shellRules;
        wrapperExclusions = wrapperExclusions == null ? defaultWrapperExclusions() : wrapperExclusions;
        substitutionRules =
                substitutionRules == null ? CommandPermissionConfiguration.defaultRules() : substitutionRules;
        toleratedRedirects =
                toleratedRedirects == null ? List.of("2>/dev/null", ">/dev/null", "2>&1") : toleratedRedirects;
    }

    public static List<CommandPermissionConfiguration> defaultShellRules() {
        return List.of(
                shellRule("cd", null),
                shellRule(
                        "xargs",
                        new CommandArgumentsConfiguration(
                                List.of(
                                        "-0",
                                        "--null",
                                        "-r",
                                        "--no-run-if-empty",
                                        "-t",
                                        "--verbose",
                                        "-p",
                                        "--interactive",
                                        "-x",
                                        "--exit",
                                        "-o",
                                        "--open-tty"),
                                List.of(
                                        "-d",
                                        "--delimiter",
                                        "-E",
                                        "-L",
                                        "-n",
                                        "--max-args",
                                        "-P",
                                        "--max-procs",
                                        "-s",
                                        "--max-chars",
                                        "-a",
                                        "--arg-file"),
                                true)));
    }

    public static List<String> defaultWrapperExclusions() {
        return List.of("sh", "bash", "dash", "zsh", "ksh", "fish", "csh", "tcsh", "env", "xargs");
    }

    private static CommandPermissionConfiguration shellRule(
            final String name, final CommandArgumentsConfiguration arguments) {
        return new CommandPermissionConfiguration(
                new CommandStartMatcherConfiguration(
                        new CommandOptionsConfiguration(List.of(name)), List.of(), arguments, true),
                PermissionMode.YOLO,
                null);
    }
}
