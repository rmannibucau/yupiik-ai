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
package io.yupiik.ia.agent.core.shell.slash;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.agent.AgentEvent.UsageUpdated.Quota;
import io.yupiik.ia.agent.core.cli.slash.SlashCommandSpec;
import io.yupiik.ia.agent.core.cli.slash.SlashGroup;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.usage.QuotaSnapshotStore;
import java.time.Instant;
import java.util.List;

/**
 * {@code /usage} slash command: shows the current provider's account usage/rate-limit quota for
 * this session. Native Codex providers refresh their quota; ACP providers report the data already
 * supplied by their peer (without starting or querying it).
 */
@ApplicationScoped
public class UsageCommands implements SlashCommandSet {

    private final QuotaSnapshotStore quotaStore;

    public UsageCommands(final QuotaSnapshotStore quotaStore) {
        this.quotaStore = quotaStore;
    }

    @Override
    public String title() {
        return "Usage inspection";
    }

    @Override
    public List<SlashCommand> commands() {
        return List.of(SlashCommand.of(
                new SlashCommandSpec(
                        "/usage",
                        null,
                        "show the current provider's account usage/rate-limit quota (refreshes native Codex usage; uses reported ACP data)",
                        SlashGroup.INSPECT),
                SlashAction.sync(this::usage)));
    }

    private ShellOutcome usage(final String arg, final ShellEnv env) {
        final var sessionId = env.session() == null ? null : env.session().sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return ShellOutcome.status("no active session to show usage for");
        }
        final var runtime = env.session().runtime();
        if (AcpShell.selected(runtime)) {
            final var delegate = runtime.acpDelegate();
            final var quota = runtime.quotaSnapshot();
            runtime.refreshUsage();
            final var summary = "Usage from " + AcpShell.providerLabel(runtime) + ": "
                    + (delegate == null ? "not reported yet" : delegate.usageSummary());
            return quota.supported()
                    ? ShellOutcome.transcript(render(quota) + "\n" + summary)
                    : ShellOutcome.status(summary + " (account quota not reported)");
        }
        // ensure this session's provider is attached (first run) and force a fresh fetch
        if (env.session().chatSettings() != null) {
            quotaStore.attach(sessionId, env.session().chatSettings());
        }
        final var view = quotaStore.refresh(sessionId);
        // push the freshly-refreshed snapshot to the TUI/web sidebar gauge (a /usage always
        // reflects live usage, including a fully-reached quota), so it is not hidden behind the
        // command's own table: re-emit a UsageUpdated exactly like a provider switch does.
        final var loop =
                env.session().runtime() == null ? null : env.session().runtime().loop();
        if (loop != null) {
            loop.pushUsageQuota();
        }
        if (!view.supported()) {
            return ShellOutcome.status(
                    "usage not supported by the current provider (set capabilities.codex.enableUsage to turn it on)");
        }
        if (view.snapshot() == null
                || view.snapshot().planType() == null
                || view.snapshot().rateLimits() == null
                || view.snapshot().rateLimits().isEmpty()) {
            return ShellOutcome.status(
                    "no usage data available for this account (are you logged in? run /codex login)");
        }
        return ShellOutcome.transcript(render(Quota.of(view.enabled(), view.supported(), view.snapshot())));
    }

    /** Renders the usage snapshot as a markdown table (shared shape with the other inspection commands). */
    private static String render(final Quota quota) {
        final var sb = new StringBuilder("# Usage\n\n");
        sb.append("plan: ")
                .append(quota.planType() == null ? "(unknown)" : quoted(quota.planType()))
                .append('\n');
        final var credits = quota.creditsUnlimited() ? "unlimited" : quota.creditsBalance();
        if (credits != null) {
            sb.append("credits: ").append(credits).append('\n');
        }
        sb.append('\n');
        final var header = List.of("window", "used", "reset");
        final var rows = quota.windows().stream()
                .map(l -> List.of(
                        SlashRegistry.cell(l.label() == null ? l.kind() : l.label()),
                        l.usedPercent() == null ? "-" : Math.round(l.usedPercent()) + "%",
                        l.resetAtEpochSeconds() == null || l.resetAtEpochSeconds() <= 0
                                ? "-"
                                : Instant.ofEpochSecond(l.resetAtEpochSeconds()).toString()))
                .toList();
        if (!rows.isEmpty()) {
            sb.append(SlashRegistry.table(header, rows));
        } else {
            sb.append("(no rate-limit window reported)\n");
        }
        return sb.toString();
    }

    private static String quoted(final String value) {
        return "`" + value + "`";
    }
}
