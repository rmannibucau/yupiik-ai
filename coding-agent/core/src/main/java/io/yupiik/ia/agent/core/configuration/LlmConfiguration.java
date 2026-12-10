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

@JsonModel
public record LlmConfiguration(
        @Property(
                defaultValue = "3",
                documentation =
                        "Maximum attempts for a model request after rate limiting (HTTP 429), server errors (5xx), or network failures. "
                                + "Defaults to 3, including the first attempt.")
        int retriesMaxAttempts,

        @Property(
                defaultValue = "500L",
                documentation =
                        "Starting delay between retries, in milliseconds. Defaults to 500. The delay grows exponentially with a small "
                                + "random variation.")
        long retriesBaseDelayMs,

        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum requests YCA starts per minute. `0` (default) does not impose a client-side rate limit.")
        int rateLimitRequestsPerMinute,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Maximum simultaneous model requests per provider. `0` or a negative number (default `-1`) sets no fixed cap; "
                                + "YCA can still reduce concurrency in response to provider limits. A provider can override this setting.")
        int maxConcurrent,

        @Property(
                defaultValue = "300000L",
                documentation =
                        "Maximum delay in milliseconds that YCA honors from a provider's `Retry-After` header or concurrency-limit "
                                + "response. Defaults to 300,000 (5 minutes).")
        long retryAfterMaxWaitMs,

        @Property(
                defaultValue = "3600000L",
                documentation =
                        "Do not retry an HTTP 429 `usage_limit_reached` response if the provider reports that the quota will reset more "
                                + "than this many milliseconds in the future. Defaults to 3,600,000 (1 hour).")
        long usageLimitRetryThresholdMs,

        @Property(
                defaultValue = "900000L",
                documentation =
                        "Milliseconds before YCA restores the configured concurrency cap after lowering it in response to a provider "
                                + "concurrency limit. Defaults to 900,000 (15 minutes).")
        long concurrencyAdaptationMs,

        @Property(
                defaultValue = "300000L",
                documentation =
                        "Milliseconds to wait for an available request slot before returning a retryable timeout. Defaults to 300,000 "
                                + "(5 minutes); `0` or a negative number waits indefinitely.")
        long concurrencyAcquireTimeoutMs,

        @Property(
                defaultValue = "true",
                documentation =
                        "If the provider rejects a request because its context is too long, compact the conversation and retry once. On "
                                + "by default.")
        boolean retryOnContextOverflow,

        @Property(
                defaultValue = "250",
                documentation =
                        "Maximum model rounds per turn before YCA stops for reaching the limit. Defaults to 250; a negative number "
                                + "removes this round limit, but other safeguards and cancellation still apply. Automatic continuation for "
                                + "unfinished tasks starts a fresh window. Model or provider tuning can override the default; a positive subagent "
                                + "cap still applies.")
        int maxIterations,

        @Property(
                defaultValue = "8",
                documentation =
                        "Consecutive read-only rounds that revisit only known files or results before YCA stops the turn. Defaults to "
                                + "8. `0` disables this guard; a negative value allows a reminder but no forced stop. Model or provider tuning "
                                + "can override this setting.")
        int plateauRounds,

        @Property(
                defaultValue = "20",
                documentation =
                        "Consecutive read-only rounds that keep finding new information without answering before YCA asks the model "
                                + "once to wrap up. Defaults to 20; `0` disables the reminder. This does not stop the turn.")
        int explorationNudgeRounds,

        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.PlateauFeedbackMode.NUDGE_2",
                documentation =
                        "When to warn the model before stopping repetitive read-only exploration. `nudge_2` (default) warns two rounds "
                                + "before the limit, `nudge_1` one round before it, and `none` gives no warning. Model or provider tuning can "
                                + "override this setting.")
        PlateauFeedbackMode plateauFeedback,

        @Property(
                defaultValue = "true",
                documentation =
                        "Automatically ask the model to continue when its output limit cuts off a reply with no tool calls. On by "
                                + "default, up to `truncationContinuesMax`. After that, YCA continues only if the unfinished-task rules allow it; "
                                + "otherwise it reports an error.")
        boolean continueOnTruncation,

        @Property(
                defaultValue = "3",
                documentation =
                        "Maximum automatic continuations of a reply cut off by its output limit. Defaults to 3. From the second "
                                + "continuation, YCA asks the model to work in smaller steps instead of resuming verbatim.")
        int truncationContinuesMax,

        @Property(
                defaultValue = "2",
                documentation =
                        "Maximum retries for consecutive replies with neither visible text nor tool calls. Defaults to 2; `0` disables "
                                + "retries. Text or a tool call resets the count. After retries run out, YCA applies the unfinished-task "
                                + "continuation rules or reports an error.")
        int emptyCompletionRetriesMax,

        @Property(
                defaultValue = "2",
                documentation =
                        "Maximum retries if the connection breaks after part of a streamed reply arrives. Defaults to 2; `0` stops on "
                                + "the first failure. Each retry waits and restarts the full request.")
        int streamRetriesMaxAttempts,

        @Property(
                defaultValue = "16000",
                documentation =
                        "Default maximum characters for system instructions: 16,000. Model settings take precedence over provider "
                                + "tuning, then this setting, then a limit based on the provider's context window. Small windows may need a lower "
                                + "effective limit.")
        int systemPromptMaxChars) {}
