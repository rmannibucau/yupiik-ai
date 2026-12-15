/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.yupiik.ia.agent.core.tools.builtin;

import static io.yupiik.ia.agent.core.tools.Schemas.str;

import io.yupiik.ia.agent.core.tools.ArtifactOutput;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** Explicitly registered only: no discovery annotation, constructor handler, paths or legacy output. */
public final class ArtifactOutputTool implements EmbeddedTool {
    private static final Set<String> FIELDS = Set.of("html", "title", "summary", "retryKey", "expirySeconds");
    private final String reportGuidance;

    public ArtifactOutputTool() {
        this("");
    }

    public ArtifactOutputTool(final String reportGuidance) {
        this.reportGuidance = reportGuidance;
    }

    @Override
    public String name() {
        return "artifact_output";
    }

    @Override
    public String description(final Path workdir) {
        return "Submit bounded inline static HTML output to this task's controller. Use a stable retryKey for retries. "
                + "For visual summaries, use divs with inline flex, gap, padding, border-radius and literal colors. "
                + "Include status labels as well as color. Scripts, event handlers and author CSS rules are stripped. "
                + "Pass only the supported fields; do not supply a file path or fetch URL instead of inline HTML. "
                + "The HTML may contain links and labels allowed by the report policy. "
                + "The controller selects the report owner and transaction, sanitizes the HTML, and authorizes output."
                + (reportGuidance.isEmpty() ? "" : " " + reportGuidance);
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.EDIT;
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "html", str("Inline static HTML, not a path or fetch URL. Controller limits apply."),
                        "title", str("Plain-text title: at most 512 UTF-8 bytes and subject to controller limits."),
                        "summary",
                                str("Plain-text summary: at most 8192 UTF-8 bytes and subject to controller limits."),
                        "retryKey",
                                str(
                                        "Stable opaque key: letters, digits, underscore or hyphen. Controller limits apply."),
                        "expirySeconds", Schemas.intProp("Optional narrower expiry in seconds (1..604800).")),
                "html",
                "title",
                "summary",
                "retryKey");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        if (context == null || context.artifactOutput() == null) {
            return ToolResult.error("Artifact output authority is not bound");
        }
        final var task = context.sandbox().taskPolicy();
        if (task == null
                || !context.sandbox().enabled()
                || !task.tools().contains(name())
                || (context.allowedTools() != null && !context.allowedTools().contains(name()))) {
            return ToolResult.error("Artifact output requires an admitted mandatory task sandbox and tool ceiling");
        }
        context.sandbox().checkActive();
        if (context.isCancelled() || context.isCallCancelled()) {
            return ToolResult.error("Artifact output cancelled");
        }
        final ArtifactOutput.Request request;
        try {
            if (args == null || !FIELDS.containsAll(args.keySet())) {
                throw new IllegalArgumentException(
                        "Only inline artifact fields are accepted; no paths or owner identifiers");
            }
            final var expiry = args.get("expirySeconds");
            if (args.containsKey("expirySeconds") && !(expiry instanceof Number)) {
                throw new IllegalArgumentException("expirySeconds must be an integer");
            }
            request = new ArtifactOutput.Request(
                    text(args, "html"),
                    text(args, "title"),
                    text(args, "summary"),
                    text(args, "retryKey"),
                    expiry == null ? null : new BigDecimal(expiry.toString()).longValueExact());
        } catch (final IllegalArgumentException | ArithmeticException invalid) {
            return ToolResult.error("Invalid artifact payload");
        }
        // The controller owns authentication, current revocation, privacy, sanitation and quota checks.
        // Do not catch callback failures: ordinary dispatch keeps diagnostics out of model history.
        context.artifactOutput().submit(request);
        return ToolResult.ok("Artifact submitted");
    }

    private static String text(final Map<String, Object> args, final String name) {
        if (!(args.get(name) instanceof String value)) {
            throw new IllegalArgumentException("Expected inline text");
        }
        return value;
    }
}
