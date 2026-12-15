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
package io.yupiik.ia.agent.tui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@ApplicationScoped
@RootConfiguration("yca.tui")
@JsonModel
public record TuiConfiguration(
        @Property(documentation = "Choose the terminal UI theme at startup.")
        TuiThemeConfiguration theme,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for panel titles and highlights. The default, auto, uses the active theme's accent color.")
        String accent,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for labels and emphasis. The default, auto, uses the active theme's primary color.")
        String primary,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for the ready state and low context usage. The default, auto, uses the active theme's success"
                                + " color.")
        String success,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for the busy state, approval prompts and medium context usage. The default, auto, uses the"
                                + " active theme's warning color.")
        String warning,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for errors and high context usage. The default, auto, uses the active theme's error color.")
        String error,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for gauges and informational values. The default, auto, uses the active theme's info color.")
        String info,

        @Property(
                defaultValue = "\"auto\"",
                documentation = "Hex color for regular text. The default, auto, uses the active theme's text color.")
        String text,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for hints and secondary values. The default, auto, uses the active theme's muted text color.")
        String textMuted,

        @Property(
                defaultValue = "-1.0",
                documentation =
                        "How much reasoning text blends into the background. Higher values make the text fainter (effective range"
                                + " 0 to 0.95). The default, -1, uses thinkingOpacityDark or thinkingOpacityLight.")
        double thinkingOpacity,

        @Property(
                defaultValue = "0.22",
                documentation =
                        "How much reasoning text fades in the dark theme when thinkingOpacity is negative. Defaults to 0.22.")
        double thinkingOpacityDark,

        @Property(
                defaultValue = "0.14",
                documentation =
                        "How much reasoning text fades in the light theme when thinkingOpacity is negative. Defaults to 0.14.")
        double thinkingOpacityLight,

        @Property(
                defaultValue = "0.35",
                documentation =
                        "How much tool output text blends into the background. Higher values make it fainter (effective range"
                                + " 0.05 to 0.95). Defaults to 0.35.")
        double toolOutputOpacity,

        @Property(
                defaultValue = "\"auto\"",
                documentation = "Hex color for panel borders. The default, auto, uses the active theme's border color.")
        String border,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for the border of the focused panel. The default, auto, uses the active theme's focused border"
                                + " color.")
        String borderActive,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for panel backgrounds. The default, auto, uses the active theme's panel color.")
        String backgroundPanel,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for bold Markdown text. The default, auto, uses the primary color (the accent color in"
                                + " assistant replies).")
        String strongColor,

        @Property(
                defaultValue = "\"auto\"",
                documentation = "Hex color for inline code. The default, auto, uses the syntax highlighting theme.")
        String inlineCodeColor,

        @Property(
                defaultValue = "4000L",
                documentation =
                        "Time a temporary notification stays on screen, in milliseconds. Defaults to 4,000 (4 seconds). Set to 0"
                                + " to turn off notifications of this kind.")
        long toastDurationMillis,

        @Property(
                defaultValue = "3500L",
                documentation =
                        "Interval in milliseconds for a full redraw when the UI is idle. Defaults to 3,500. Keep it below the"
                                + " 5,000 ms render-stall timeout, or use 0 to turn off idle redraws. Changes still redraw the screen"
                                + " normally.")
        long heartbeatMillis,

        @Property(
                defaultValue = "true",
                documentation =
                        "Save submitted prompts to <storageHome>/history so they can be recalled after a restart. On by default."
                                + " Turning this off keeps Up/Down recall for the current session but does not save it to disk.")
        boolean history,

        @Property(
                defaultValue = "\"unicode\"",
                documentation = "Use unicode (default) for symbols or ascii if the terminal font cannot display them.")
        String glyphs,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Syntax highlighting colors: auto (default) follows the UI theme, or choose one-dark or one-light.")
        String codeTheme,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Use auto (default) to detect and format Markdown, JSON, XML, YAML and diffs in tool output. Use off to"
                                + " show raw output.")
        String toolOutputFormat,

        @Property(
                documentation = "Optional prices for estimating session costs, in USD per million tokens. Enter each as"
                        + " model-substring=input/output, for example gpt-4.1-mini=0.4/1.6. The first matching entry wins; omit the"
                        + " list to hide cost estimates.")
        List<String> pricing,

        @Property(documentation = "Limit how much conversation history the terminal UI keeps in memory.")
        TuiTranscriptConfiguration transcript,

        @Property(
                documentation = "Set colors for log messages shown in the terminal UI with yca.tui.log.<level>.color.")
        TuiLogConfiguration log,

        @Property(
                defaultValue = "true",
                documentation =
                        "Hide the terminal's own cursor and show only the UI's prompt cursor. On by default. Turn it off to show"
                                + " both.")
        boolean hideCursor,

        @Property(
                defaultValue = "3",
                documentation =
                        "Rows to scroll per mouse wheel step or Up/Down key press in the transcript or an overlay. Defaults to 3;"
                                + " nonpositive values use the default.")
        int scrollLines,

        @Property(
                defaultValue = "10",
                documentation =
                        "Rows to scroll per Page Up or Page Down key press in the transcript or an overlay. Defaults to 10;"
                                + " nonpositive values use the default.")
        int scrollPageLines,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Screen background color. The default, auto, or a blank value leaves the terminal background untouched,"
                                + " preserving terminal transparency. A hex color is blended with the detected terminal background using"
                                + " backgroundOpacity. Panels have their own background color.")
        String background,

        @Property(
                defaultValue = "0.8",
                documentation =
                        "How much an explicit screen color blends toward the detected terminal background: 0 uses the"
                                + " configured color, 1 uses the detected color, and the default is 0.8. For actual terminal"
                                + " transparency, leave background set to auto or blank.")
        double backgroundOpacity,

        @Property(
                defaultValue = "\"auto\"",
                documentation =
                        "Hex color for the status badge that warns when yolo approval mode is active. The default, auto, uses the"
                                + " active theme's warning badge color.")
        String yolo,

        @Property(documentation = "Set how much tool output each tab keeps for Ctrl+O and expanded tool cards.")
        ToolOutputConfiguration toolOutput,

        @Property(
                documentation =
                        "Set colors for Markdown block quotes and callouts. Use auto to follow the active theme.")
        MarkdownColors markdown) {

    @JsonModel
    public record MarkdownColors(
            @Property(
                    defaultValue = "\"auto\"",
                    documentation =
                            "Hex color for the bar next to a block quote. The default, auto, uses the muted text color.")
            String quote,

            @Property(
                    defaultValue = "\"auto\"",
                    documentation = "Hex color for NOTE callouts. The default, auto, uses the info color.")
            String note,

            @Property(
                    defaultValue = "\"auto\"",
                    documentation = "Hex color for TIP callouts. The default, auto, uses the success color.")
            String tip,

            @Property(
                    defaultValue = "\"auto\"",
                    documentation = "Hex color for IMPORTANT callouts. The default, auto, uses the primary color.")
            String important,

            @Property(
                    defaultValue = "\"auto\"",
                    documentation = "Hex color for WARNING callouts. The default, auto, uses the warning color.")
            String warning,

            @Property(
                    defaultValue = "\"auto\"",
                    documentation = "Hex color for CAUTION callouts. The default, auto, uses the error color.")
            String caution) {}

    /**
     * Retention limits of the captured tool outputs (see {@link TuiConfiguration#toolOutput()}).
     */
    @JsonModel
    public record ToolOutputConfiguration(
            @Property(
                    defaultValue = "128",
                    documentation =
                            "Maximum number of distinct tool calls kept per tab. Defaults to 128. Updates to a tool call do not count"
                                    + " as new calls.")
            int maxEntries,

            @Property(
                    defaultValue = "262144",
                    documentation =
                            "Maximum characters kept per tool output. Defaults to 262,144. Longer outputs are marked as shortened and"
                                    + " only the end is kept.")
            int maxOutputChars,

            @Property(
                    defaultValue = "0L",
                    documentation =
                            "Maximum characters kept across all tool outputs in one tab. YCA drops the oldest calls first to stay"
                                    + " within this limit. The default, 0, adds no total limit; the per-call and call-count limits still apply.")
            long maxTotalChars) {}
}
