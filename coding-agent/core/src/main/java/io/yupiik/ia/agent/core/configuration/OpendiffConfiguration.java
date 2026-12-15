/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Trusted, inline presentation settings for standalone offline diff documents. */
@JsonModel
public record OpendiffConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.OpendiffConfiguration.DEFAULT_TEMPLATE",
                documentation =
                        "Trusted Handlebars template for the offline diff page. It can use `diff`, script-safe `diffJson`, `raw`, "
                                + "`files`, `stat` (`files`, `additions`, `deletions`), `singleHtml`, `splitHtml`, `branch`, `status`, "
                                + "`untracked`, `sessionId`, `sessionTitle`, `css`, `script`, `topHtml`, and `bottomHtml`. Double braces escape "
                                + "text; use triple braces only for trusted HTML.")
        String template,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.OpendiffConfiguration.DEFAULT_CSS",
                documentation =
                        "Trusted inline CSS for the offline diff page. The default styles both layouts and syntax highlighting without "
                                + "loading external resources.")
        String css,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.OpendiffConfiguration.DEFAULT_SCRIPT",
                documentation =
                        "Trusted inline JavaScript for the diff page. By default it switches between layouts without a network "
                                + "connection.")
        String script,

        @Property(defaultValue = "\"\"", documentation = "Trusted HTML to display above the diff. Empty by default.")
        String topHtml,

        @Property(defaultValue = "\"\"", documentation = "Trusted HTML to display below the diff. Empty by default.")
        String bottomHtml,

        @Property(
                defaultValue = "10485760",
                documentation =
                        "Maximum output captured per Git command, in bytes. Defaults to 10,485,760 (10 MiB). YCA rejects oversized "
                                + "output instead of displaying a partial diff.")
        int maxDiffBytes) {
    public static final String DEFAULT_TEMPLATE = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>{{sessionId}} - {{sessionTitle}}</title><style>{{{css}}}</style></head>
            <body><header><strong>{{sessionId}} - {{sessionTitle}}</strong><span>Branch: {{branch}}</span>
            <nav aria-label="Diff layout"><button type="button" data-layout="single" aria-pressed="true">Single</button><button type="button" data-layout="split" aria-pressed="false">Side by side</button></nav></header>
            {{{topHtml}}}<main><p>{{stat.files}} files; +{{stat.additions}} / -{{stat.deletions}}</p><details><summary>Working tree status</summary><pre>{{status}}</pre></details>
            <details><summary>Untracked files (not diffed)</summary><ul>{{#each untracked}}<li>{{this}}</li>{{/each}}</ul></details>
            <div id="single">{{{singleHtml}}}</div><div id="split" hidden>{{{splitHtml}}}</div></main>{{{bottomHtml}}}
            <script type="application/json" id="diff-data">{{{diffJson}}}</script><script>{{{script}}}</script></body></html>
            """;
    public static final String DEFAULT_CSS = """
            :root{font-family:system-ui,sans-serif;background:#fff;color:#1f2328}body{margin:0}
            header{position:sticky;top:0;background:#f6f8fa;border-bottom:1px solid #d1d9e0;padding:1em;display:flex;flex-wrap:wrap;gap:1em;align-items:center;z-index:1;overflow-wrap:anywhere}
            nav{margin-left:auto;white-space:nowrap}button{padding:.4em .8em;cursor:pointer}button[aria-pressed=true]{font-weight:bold}
            main{padding:1em}section{border:1px solid #d1d9e0;border-radius:6px;margin:1em 0;overflow:hidden}h2{font-size:.9em;background:#f6f8fa;margin:0;padding:.6em;overflow-wrap:anywhere}
            table{width:100%;table-layout:fixed;border-collapse:collapse;border-spacing:0;font:13px/20px ui-monospace,monospace}col.gutter{width:4em}td{padding:0;vertical-align:top}
            td.number{color:#59636e;text-align:right;padding:0 .5em;user-select:none;background:#f6f8fa}td.code{white-space:pre-wrap;overflow-wrap:anywhere;padding:0 .5em}
            pre{margin:0;font:inherit;white-space:pre-wrap;overflow-wrap:anywhere;min-height:20px}.add{background:#dafbe1}.delete{background:#ffebe9}.hunk,.meta{background:#ddf4ff;color:#59636e}
            .marker{display:block;color:#59636e}.empty{background:#f6f8fa}[hidden]{display:none!important}
            .token.keyword,.token.boolean{color:#cf222e}.token.string,.token.character{color:#0a3069}.token.comment{color:#6e7781}
            .token.number,.token.function,.token.attribute{color:#0550ae}.token.type,.token.annotation{color:#8250df}.token.tag{color:#116329}
            """;
    public static final String DEFAULT_SCRIPT = """
            document.querySelectorAll('button[data-layout]').forEach(button=>button.addEventListener('click',()=>{const split=button.dataset.layout==='split';document.getElementById('single').hidden=split;document.getElementById('split').hidden=!split;document.querySelectorAll('button[data-layout]').forEach(item=>item.setAttribute('aria-pressed',String(item===button)));}));
            """;

    public OpendiffConfiguration {
        template = template == null ? DEFAULT_TEMPLATE : template;
        css = css == null ? DEFAULT_CSS : css;
        script = script == null ? DEFAULT_SCRIPT : script;
        topHtml = topHtml == null ? "" : topHtml;
        bottomHtml = bottomHtml == null ? "" : bottomHtml;
        if (maxDiffBytes < 0) {
            throw new IllegalArgumentException("maxDiffBytes must be positive");
        }
        maxDiffBytes = maxDiffBytes == 0 ? 10485760 : maxDiffBytes;
    }
}
