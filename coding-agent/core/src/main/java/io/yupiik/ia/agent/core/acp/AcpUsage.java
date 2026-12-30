/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import io.yupiik.ia.agent.core.agent.AgentEvent.UsageUpdated;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Display-only accounting for one ACP delegate, independent of the parked native tracker. */
final class AcpUsage {
    private final SessionRuntime runtime;
    private final BooleanSupplier selected;
    private final Supplier<UsageUpdated.Quota> quota;
    private final Lock lock = new ReentrantLock();
    private Usage totals = Usage.EMPTY;
    private boolean promptDeltas;
    private int contextTokens;
    private double contextPercent;
    private long contextSize;

    AcpUsage(final SessionRuntime runtime, final BooleanSupplier selected, final Supplier<UsageUpdated.Quota> quota) {
        this.runtime = runtime;
        this.selected = selected;
        this.quota = quota;
    }

    void update(final Map<String, Object> update) {
        lock.lock();
        try {
            final var used = count(update.get("used"));
            final var size = count(update.get("size"));
            if (used < 0 || size <= 0) {
                return;
            }
            contextTokens = asInt(used);
            contextSize = size;
            contextPercent = 100.0 * used / size;
            // The existing event has no monetary field; ACP cost is not an account quota.
            refresh();
        } finally {
            lock.unlock();
        }
    }

    boolean call(final Map<String, Object> update) {
        if (!(update.get("usage") instanceof Map<?, ?> usage)) {
            return false;
        }
        lock.lock();
        try {
            final var call = read(usage, "cachedReadTokens", "cachedWriteTokens", "thoughtTokens", false, true);
            if (call == null) {
                return false;
            }
            accumulate(call);
            return true;
        } finally {
            lock.unlock();
        }
    }

    void result(final Map<String, Object> result, final boolean receivedCall, final boolean codex) {
        if (receivedCall) {
            return;
        }
        lock.lock();
        try {
            // Codex ACP v1 sends the same prompt-local count in two formats. The quota
            // extension identifies these deltas and survives removal of the legacy usage field.
            if (result.get("_meta") instanceof Map<?, ?> meta
                    && meta.get("quota") instanceof Map<?, ?> quota
                    && quota.get("token_count") instanceof Map<?, ?> count) {
                final var prompt =
                        read(count, "cachedInputTokens", "cacheWriteInputTokens", "reasoningOutputTokens", true, false);
                if (prompt != null) {
                    accumulate(prompt);
                    return;
                }
            }
            if (!(result.get("usage") instanceof Map<?, ?> usage)) {
                return;
            }
            // Unmarked legacy peers can report session snapshots. Codex uses prompt deltas.
            final var delta = codex || promptDeltas;
            final var snapshot = read(usage, "cachedReadTokens", "cachedWriteTokens", "thoughtTokens", delta, false);
            if (snapshot != null) {
                if (delta) {
                    accumulate(snapshot);
                } else {
                    totals = snapshot;
                    refresh();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void accumulate(final Usage delta) {
        promptDeltas = true;
        totals = new Usage(
                add(totals.promptTokens(), delta.promptTokens()),
                add(totals.completionTokens(), delta.completionTokens()),
                add(totals.totalTokens(), delta.totalTokens()),
                saturatingAdd(totals.cacheReadTokens(), delta.cacheReadTokens()),
                saturatingAdd(totals.cacheWriteTokens(), delta.cacheWriteTokens()),
                add(totals.reasoningTokens(), delta.reasoningTokens()),
                0,
                add(totals.contextInputTokens(), delta.contextInputTokens()));
        refresh();
    }

    private static Usage read(
            final Map<?, ?> usage,
            final String cacheReadField,
            final String cacheWriteField,
            final String reasoningField,
            final boolean freshInput,
            final boolean perCall) {
        final var input = count(usage.get("inputTokens"));
        final var output = count(usage.get("outputTokens"));
        final var total = count(usage.get("totalTokens"));
        if (input < 0 || output < 0 || total < 0 || perCall && total != saturatingAdd(input, output)) {
            return null;
        }
        final var cacheRead = Math.max(0, count(usage.get(cacheReadField)));
        final var cacheWrite = Math.max(0, count(usage.get(cacheWriteField)));
        final var fullInput = freshInput ? saturatingAdd(saturatingAdd(input, cacheRead), cacheWrite) : input;
        return new Usage(
                asInt(perCall ? Math.max(0, input - saturatingAdd(cacheRead, cacheWrite)) : input),
                asInt(output),
                asInt(total),
                cacheRead,
                cacheWrite,
                asInt(Math.max(0, count(usage.get(reasoningField)))),
                0,
                asInt(fullInput));
    }

    AcpDelegate.UsageSnapshot snapshot() {
        lock.lock();
        try {
            return new AcpDelegate.UsageSnapshot(
                    totals == Usage.EMPTY ? null : totals, contextTokens, contextSize, contextPercent);
        } finally {
            lock.unlock();
        }
    }

    String summary() {
        lock.lock();
        try {
            final var context = contextSize == 0 ? "" : "context " + contextTokens + "/" + contextSize;
            if (totals == Usage.EMPTY) {
                return context.isEmpty() ? "not reported yet" : context;
            }
            return "in " + totals.contextInputTokens() + ", out " + totals.completionTokens() + ", total "
                    + totals.totalTokens() + (context.isEmpty() ? "" : ", " + context);
        } finally {
            lock.unlock();
        }
    }

    void refresh() {
        lock.lock();
        try {
            if (selected.getAsBoolean()) {
                final var account = quota.get();
                runtime.publish(new UsageUpdated(
                        totals,
                        contextTokens,
                        contextPercent,
                        0,
                        -1,
                        null,
                        runtime.sessionId(),
                        null,
                        null,
                        account == null ? UsageUpdated.Quota.NONE : account,
                        runtime.workdir()));
            }
        } finally {
            lock.unlock();
        }
    }

    private static long count(final Object value) {
        try {
            final var number = AcpWire.integer(value);
            return number == null ? -1 : number;
        } catch (final NumberFormatException ignored) {
            return -1;
        }
    }

    private static int asInt(final long value) {
        return (int) Math.min(Integer.MAX_VALUE, value);
    }

    private static int add(final int left, final int right) {
        return asInt((long) left + right);
    }

    private static long saturatingAdd(final long left, final long right) {
        return Math.min(Long.MAX_VALUE - left, right) + left;
    }
}
