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
package io.yupiik.ia.agent.github.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

/** Markdown presentation only; correlation markers and publication policy remain host-owned. */
@RootConfiguration("github.review.presentation")
public record ReviewPresentationConfiguration(
        @Property(
                defaultValue =
                        "\"## \\uD83D\\uDCCB Conclusion\\n\\n{{{conclusion}}}\\n\\n"
                                + "## Scope and evidence\\n\\n"
                                + "Agent-reported inspections (not independently verified by the host):\\n\\n"
                                + "{{#each inspections}}### {{{question}}}\\n\\n"
                                + "{{{conclusion}}}\\n\\nEvidence: {{{evidence}}}\\n\\n"
                                + "References:\\n{{#each references}}- `{{{path}}}`{{#if symbol}}: `{{{symbol}}}`{{/if}}{{/each}}{{newline}}{{/each}}\\n"
                                + "## \\uD83D\\uDD0E Findings\\n\\n"
                                + "{{#if findings}}{{#if nativeCommentsPosted}}"
                                + "{{findingCount}} finding(s) posted as inline review comments.\\n"
                                + "{{else}}{{#each findings}}"
                                + "### {{number}}. `{{{path}}}:{{line}}` ({{side}})\\n\\n"
                                + "{{{body}}}{{newline}}{{/each}}{{/if}}\\n"
                                + "{{else}}No inline findings were reported within the stated inspection scope; this is not an approval or proof that the change is defect-free.\\n{{/if}}\\n"
                                + "## \\uD83E\\uDDEA Checks\\n\\n"
                                + "Agent-reported checks (not independently verified by the host):\\n\\n"
                                + "{{#unless executedChecks}}No commands were executed.\\n\\n{{/unless}}"
                                + "{{#each checks}}- **{{{name}}}**: {{status}}"
                                + "{{#if command}} - command: `{{{command}}}`{{/if}}"
                                + "{{#if workingDirectory}} (directory: `{{{workingDirectory}}}`){{/if}}"
                                + "{{#if outcome}} - {{{outcome}}}{{/if}}{{#if reason}} - {{{reason}}}{{/if}}{{/each}}\\n\\n"
                                + "## Limitations\\n\\n"
                                + "{{#if limitations}}{{#each limitations}}- {{{this}}}{{/each}}"
                                + "{{else}}No additional limitations were reported by the agent.{{/if}}\\n\\n"
                                + "Host publication validates the head SHA and inline diff locations, not inspection coverage or command execution.\"",
                documentation =
                        "Review report Markdown template. Model: conclusion, inspections (question, references (path, symbol), conclusion, evidence), checks (name, command, workingDirectory, status, outcome, reason), executedChecks, limitations, findings (number, path, side, line, body), findingCount, nativeCommentsPosted. No summary/tests fallback. Use triple braces for literal Markdown data. The pure {{newline}} helper preserves an explicit line break at block boundaries; Fusion each joins iterations with a newline.")
        String reportTemplate,

        @Property(
                defaultValue = "\"### {{number}}. `{{{path}}}:{{line}}` ({{side}})\\n\\n{{{body}}}\"",
                documentation =
                        "Native inline finding Markdown template. Model: number, path, side, line, body. Severity is not supplied by the finding schema; do not infer it. Use triple braces for literal Markdown data. The pure {{newline}} helper preserves an explicit line break at block boundaries; Fusion each joins iterations with a newline.")
        String findingTemplate) {}
