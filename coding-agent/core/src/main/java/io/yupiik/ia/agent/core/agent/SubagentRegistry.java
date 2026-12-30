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
package io.yupiik.ia.agent.core.agent;

import static java.util.stream.Collectors.joining;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.lifecycle.Destroy;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.shell.ConversationTranscript;
import io.yupiik.ia.agent.core.shell.SpeakerLabels;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import java.util.stream.Stream;

@ApplicationScoped
public class SubagentRegistry implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(SubagentRegistry.class.getName());

    private final CodingAgentConfiguration configuration;
    private final ProviderManager providerManager;
    private final JsonMapper mapper;
    private final Map<String, SubagentState> subagents = new ConcurrentHashMap<>();
    private final ReentrantLock admissionLock = new ReentrantLock();
    private final java.util.concurrent.locks.Condition completion = admissionLock.newCondition();
    private long completionVersion;
    private boolean closed;
    private long completedSequence;
    private final Map<String, ConversationTranscript> subagentTranscripts = new ConcurrentHashMap<>();
    /**
     * The effective (provider, model) tuple of a sub-agent, captured when its runner resolves the
     * model routing, so {@link #transcriptOf} can seed the transcript's default speaker labels from
     * what the child actually runs on instead of the process-wide current provider.
     */
    private final Map<String, TranscriptIdentity> transcriptIdentities = new ConcurrentHashMap<>();

    private record CompletedResult(String parentSessionId, SubagentResult result) {}

    private record ResultDelivery(String parentSessionId, long invocation, boolean claimed) {}

    // Small receipts, not summaries: collection can remove state before a delayed runner push.
    // Guarded by admissionLock and retained independently of the destructive collect API.
    private final Map<String, ResultDelivery> resultDeliveries = new LinkedHashMap<>();

    /**
     * Completed sub-agent results keyed by sub-agent id. Kept separately from {@link #subagents} so
     * {@code collect} can still return a finished result even after the state was LRU-evicted from
     * {@link #subagents} (the {@code get -> collect} race). Bounded (via an insertion-ordered eviction
     * policy) above the state-map bound so a result whose state was just evicted survives a delayed collect.
     */
    private final Map<String, CompletedResult> completedResults =
            // Ownership probes must not reorder foreign results; collection remains insertion-ordered.
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, CompletedResult> eldest) {
                    return size() > Math.max(maxCompletedStates(), 64);
                }
            });

    /**
     * Process-wide per-target-provider in-flight sub-agent count: the admission cap is global per
     * instance. Bounded by the number of configured providers, so no session-keyed cleanup is needed.
     */
    private final ConcurrentHashMap<String, AtomicInteger> providerSubagents = new ConcurrentHashMap<>();
    // One foreground slot per root provider with active children; reference counts are guarded by admissionLock.
    private final Map<String, Integer> rootProviderReservations = new LinkedHashMap<>();

    /** The per-session cap ({@code yca.subagents.maxConcurrent}): the "number of sub agents per session" limit. */
    private final int sessionMaxConcurrent;

    private final SpeakerLabels speakerLabels;

    /**
     * Creates a registry whose subagent transcripts use reduced tool activity summaries without parsing JSON.
     * Prefer {@link #SubagentRegistry(CodingAgentConfiguration, ProviderManager, SpeakerLabels, JsonMapper)}
     * for JSON-aware summaries.
     */
    public SubagentRegistry(final CodingAgentConfiguration configuration, final ProviderManager providerManager) {
        this(configuration, providerManager, null);
    }

    /**
     * Uses the supplied speaker labels, but subagent transcripts still use reduced tool activity summaries
     * without parsing JSON. Prefer
     * {@link #SubagentRegistry(CodingAgentConfiguration, ProviderManager, SpeakerLabels, JsonMapper)}
     * for JSON-aware summaries.
     */
    public SubagentRegistry(
            final CodingAgentConfiguration configuration,
            final ProviderManager providerManager,
            final SpeakerLabels speakerLabels) {
        this(configuration, providerManager, speakerLabels, null);
    }

    /** Uses a caller-owned mapper for JSON-aware tool activity summaries in subagent transcripts. */
    public SubagentRegistry(
            final CodingAgentConfiguration configuration,
            final ProviderManager providerManager,
            final SpeakerLabels speakerLabels,
            final JsonMapper mapper) {
        this.configuration = configuration;
        this.providerManager = providerManager;
        this.speakerLabels = speakerLabels;
        this.mapper = mapper;
        this.sessionMaxConcurrent = configuration != null && configuration.subagents() != null
                ? Math.max(0, configuration.subagents().maxConcurrent())
                : 4;
    }

    protected SubagentRegistry() {
        this(null, null, null, null);
    }

    /**
     * The per-session sub-agent budget: the number of simultaneous sub-agents one session may keep
     * in flight ({@code yca.subagents.maxConcurrent}). The per-provider cap is enforced
     * separately at admission against the target provider (see {@link #start}).
     */
    public int maxConcurrent() {
        return sessionMaxConcurrent;
    }

    /** Administrative switch; session-specific concurrency is checked separately. */
    public boolean enabled() {
        return configuration != null
                && configuration.subagents() != null
                && configuration.subagents().enabled();
    }

    /** Whether the root session's effective cap permits sub-agent execution. */
    public boolean enabled(final SubagentBudget budget) {
        return enabled()
                && (budget == null ? sessionMaxConcurrent > 0 : budget.unlimited() || budget.maxConcurrent() > 0);
    }

    /** Why a sub-agent spawn was refused, surfaced to the LLM by {@code spawn_subagent}. */
    public enum RefusalReason {
        DISABLED,
        PARENT_CANCELLED,
        /** The caller shares a serial provider with the child and needs headroom. */
        PROVIDER_FORBIDDEN,
        /** Target provider already runs as many children as this route permits. */
        PROVIDER_FULL,
        /** The root provider has no room for its foreground reservation. */
        ROOT_PROVIDER_FULL,
        /** The spawning session already has {@code yca.subagents.maxConcurrent} sub-agents in flight. */
        SESSION_FULL,
        NOT_RESUMABLE,
        CONTINUATION_LIMIT,
        STALE_INVOCATION
    }

    /** Admission outcome: the started state, or the reason it was refused (null state). */
    public record StartResult(SubagentState state, RefusalReason reason) {
        public boolean admitted() {
            return state != null;
        }
    }

    public Optional<SubagentState> start(final String parentSessionId, final String task) {
        return start(parentSessionId, task, null);
    }

    public Optional<SubagentState> start(final String parentSessionId, final String task, final String name) {
        return start(parentSessionId, task, name, null);
    }

    /**
     * Starts a sub-agent, optionally with a requested model/reference.
     *
     * @param model the raw model reference from {@code spawn_subagent model=} ($provider/model or bare), or {@code null}
     *     when the caller did not request one (the provider {@code subagents.defaultModel} or parent inheritance applies).
     */
    public Optional<SubagentState> start(
            final String parentSessionId, final String task, final String name, final String model) {
        return start(new AgentRunSpec(parentSessionId, task, name, null, model, null, null, null));
    }

    /** Backward-compatible start: no target provider id, no session budget (tests, standalone). */
    public Optional<SubagentState> start(final AgentRunSpec spec) {
        final var result = start(spec, null, null);
        return Optional.ofNullable(result.state());
    }

    public StartResult start(final AgentRunSpec spec, final String providerId, final SubagentBudget budget) {
        return start(spec, providerId, null, null, budget);
    }

    /**
     * Admit a sub-agent against the two independent limits:
     * <ol>
     *   <li>the per-session cap ({@code yca.subagents.maxConcurrent}) via {@code budget};</li>
     *   <li>the per-target-provider cap (the provider's {@code maxConcurrent} when {@code >= 0},
     *       else the global {@code yca.llm.maxConcurrent}). A positive cap is reduced by one when
     *       the caller uses the target provider or its provider is unknown.</li>
     * </ol>
     * Both gates must pass. On refusal nothing is acquired or reserved (no leak), and the reason is
     * returned so {@code spawn_subagent} can hint the LLM about the limiting factor.
     *
     * @param providerId the provider the sub-agent will actually run on (from the effective model);
     *     null/blank falls back to the process-wide current provider
     * @param parentProviderId the resolved provider of the spawning session, or null if unknown
     * @param parentSubagentId the spawning child, or null for a root session
     * @param budget the spawning session's budget; null skips the per-session gate (tests, standalone)
     */
    public StartResult start(
            final AgentRunSpec spec,
            final String providerId,
            final String parentProviderId,
            final String parentSubagentId,
            final SubagentBudget budget) {
        admissionLock.lock();
        try {
            if (spec.subagentScope() != null
                    && spec.subagentScope().parentCancelled().getAsBoolean()) {
                return new StartResult(null, RefusalReason.PARENT_CANCELLED);
            }
            final var parent = parentSubagentId == null ? null : subagents.get(parentSubagentId);
            final var rootProviderId = parent != null && parent.childSessionId().equals(spec.parentSessionId())
                    ? parent.rootProviderId
                    : parentProviderId == null || parentProviderId.isBlank()
                            ? providerKey(providerId)
                            : parentProviderId;
            return startAdmitted(spec, providerId, budget, rootProviderId);
        } finally {
            unlockAdmission();
        }
    }

    private StartResult startAdmitted(
            final AgentRunSpec spec,
            final String providerId,
            final SubagentBudget budget,
            final String rootProviderId) {
        if (closed || !enabled(budget)) {
            return new StartResult(null, RefusalReason.DISABLED);
        }
        final var n = providerConcurrency(providerId);
        final var key = providerKey(providerId);
        final var sharesRootProvider = key.equals(rootProviderId);
        if (n == 1 && sharesRootProvider) {
            return new StartResult(null, RefusalReason.PROVIDER_FORBIDDEN);
        }
        if (!sharesRootProvider && rootProviderFull(rootProviderId)) {
            return new StartResult(null, RefusalReason.ROOT_PROVIDER_FULL);
        }
        if (n > 0) {
            final var counter = providerCounter(key);
            // reserve-then-rollback: atomic against concurrent spawns on the same provider
            final var reserved = counter.incrementAndGet();
            if (reserved > n - foregroundSlots(key, rootProviderId)) {
                counter.decrementAndGet();
                return new StartResult(null, RefusalReason.PROVIDER_FULL);
            }
            final var state = admit(budget, spec, key, true, rootProviderId);
            if (state == null) {
                counter.decrementAndGet();
                return new StartResult(null, RefusalReason.SESSION_FULL);
            }
            return new StartResult(state, null);
        }
        // unlimited provider (n <= 0): only the session cap applies
        final var state = admit(budget, spec, key, false, rootProviderId);
        if (state == null) {
            return new StartResult(null, RefusalReason.SESSION_FULL);
        }
        return new StartResult(state, null);
    }

    /** The per-session permit acquisition + state creation, factored so the caller rolls back the
     * provider reservation when it fails. Returns null when the session budget is exhausted.
     * The budget is stored on the state so {@code complete}/{@code cancel} can release it. */
    private SubagentState admit(
            final SubagentBudget budget,
            final AgentRunSpec spec,
            final String providerKey,
            final boolean providerPermit,
            final String rootProviderId) {
        if (budget != null && !budget.tryAcquire()) {
            return null;
        }
        if (budget != null) {
            retainedConcurrency.accumulateAndGet(budget.maxConcurrent(), Math::max);
        }
        final var id = UUID.randomUUID().toString();
        final var state = new SubagentState(id, spec, System.currentTimeMillis(), providerKey, budget, rootProviderId);
        state.owner = this;
        state.admittedBudget = budget;
        state.providerPermit = providerPermit;
        state.sessionPermit = budget != null;
        reserveRootProvider(state);
        subagents.put(id, state);
        return state;
    }

    /**
     * The target provider's concurrency N: {@code provider.maxConcurrent()} when {@code >= 0},
     * else the global {@code yca.llm.maxConcurrent()}. {@code <= 0} means unlimited (no provider gate).
     * A {@code null}/{@code "default"} provider id resolves to the process-wide current provider.
     */
    private int providerConcurrency(final String providerId) {
        final var provider = providerId == null || providerId.isBlank()
                ? (providerManager == null ? null : providerManager.current())
                : (providerManager == null ? null : providerManager.provider(providerId));
        if (provider != null && provider.maxConcurrent() >= 0) {
            return provider.maxConcurrent();
        }
        return configuration != null && configuration.llm() != null
                ? configuration.llm().maxConcurrent()
                : -1;
    }

    /** The stable counter key for a provider id: blank -> "default". */
    private String providerKey(final String providerId) {
        return providerId == null || providerId.isBlank() ? "default" : providerId;
    }

    private AtomicInteger providerCounter(final String providerKey) {
        return providerSubagents.computeIfAbsent(providerKey, _ -> new AtomicInteger());
    }

    private int foregroundSlots(final String providerKey, final String rootProviderId) {
        return providerKey.equals(rootProviderId) || rootProviderReservations.containsKey(providerKey) ? 1 : 0;
    }

    private boolean rootProviderFull(final String rootProviderId) {
        if (rootProviderReservations.containsKey(rootProviderId)) {
            return false;
        }
        final var capacity = providerConcurrency(rootProviderId);
        return capacity > 0 && providerActive(rootProviderId) >= capacity;
    }

    private void reserveRootProvider(final SubagentState state) {
        rootProviderReservations.merge(state.rootProviderId, 1, Integer::sum);
        state.rootProviderPermit = true;
    }

    /** Releases both limits held by a state (its provider reservation + its session permit). */
    private void release(final SubagentState state) {
        if (state.rootProviderPermit) {
            state.rootProviderPermit = false;
            rootProviderReservations.computeIfPresent(
                    state.rootProviderId, (_, count) -> count == 1 ? null : count - 1);
        }
        if (state.providerPermit) {
            state.providerPermit = false;
            final var counter = providerSubagents.get(state.providerId());
            if (counter != null) {
                counter.decrementAndGet();
            }
        }
        final var budget = state.subagentBudget();
        if (state.sessionPermit) {
            state.sessionPermit = false;
            budget.release();
        }
    }

    public void complete(final String subagentId, final SubagentResult result) {
        admissionLock.lock();
        try {
            final var state = subagents.get(subagentId);
            if (state != null) {
                complete(subagentId, state.invocation(), result);
            }
        } finally {
            unlockAdmission();
        }
    }

    /** Accepts exactly one completion for the current invocation. */
    public boolean complete(final String id, final long invocation, final SubagentResult result) {
        Objects.requireNonNull(result, "result");
        admissionLock.lock();
        try {
            final var state = subagents.get(id);
            if (state == null
                    || state.invocation() != invocation
                    || state.isDone()
                    || state.terminalPending
                    || (state.isCancelled() && state.workers > 0)) {
                return false;
            }

            final var resumable = result.budgetExhausted()
                    && !state.isCancelled()
                    && state.resume != null
                    && state.continues() < maxContinues();
            final var accepted = result.withInvocation(invocation, resumable);
            if (!resumable) {
                finishAfterCleanup(state, accepted);
            } else {
                publishCompletion(state, accepted);
            }
            return true;
        } finally {
            unlockAdmission();
        }
    }

    /** Keep a cancelled invocation active until the runner has unwound its tools and resources. */
    // Lifecycle methods used by other beans must delegate through the Fusion scope proxy.
    public boolean beginWork(final SubagentState state, final long invocation) {
        admissionLock.lock();
        try {
            if (closed
                    || subagents.get(state.id()) != state
                    || state.invocation() != invocation
                    || state.isDone()
                    || state.isCancelled()
                    || state.terminalPending) {
                return false;
            }
            state.workers++;
            return true;
        } finally {
            unlockAdmission();
        }
    }

    public void endWork(final SubagentState state) {
        admissionLock.lock();
        try {
            if (--state.workers == 0 && state.isCancelled() && !state.terminalPending) {
                finishAfterCleanup(state, null);
            }
        } finally {
            unlockAdmission();
        }
    }

    private void publishCompletion(final SubagentState state, final SubagentResult result) {
        state.completeLocal(result);
        rememberDelivery(state);
        state.completionOrder = ++completedSequence;
        release(state);
        completedResults.put(state.id(), new CompletedResult(state.parentSessionId(), result));
        cleanup();
        signalCompletion();
    }

    /** Claim termination under admission, but close retained resources before publishing any terminal outcome. */
    private void finishAfterCleanup(final SubagentState state, final SubagentResult result) {
        state.terminalPending = true;
        final var close = takeRetained(state);
        runCleanup(() -> {
            if (close != null) {
                runCleanup(close);
            }
            admissionLock.lock();
            try {
                if (state.isCancelled()) {
                    state.publishCancellation();
                    rememberDelivery(state);
                    release(state);
                    subagents.remove(state.id(), state);
                    completedResults.remove(state.id());
                } else {
                    publishCompletion(state, result);
                }
                state.terminalPending = false;
                signalCompletion();
            } finally {
                unlockAdmission();
            }
        });
    }

    private void signalCompletion() {
        completionVersion++;
        completion.signalAll();
    }

    public long completionVersion() {
        admissionLock.lock();
        try {
            return completionVersion;
        } finally {
            unlockAdmission();
        }
    }

    public void awaitCompletion(final long version, final boolean checkCancellation) throws InterruptedException {
        admissionLock.lockInterruptibly();
        try {
            if (!closed && completionVersion == version) {
                if (checkCancellation) {
                    // Some callers supply only a boolean probe, with no interrupt on cancellation.
                    completion.await(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    completion.await();
                }
            }
        } finally {
            unlockAdmission();
        }
    }

    private int maxContinues() {
        return configuration != null && configuration.subagents() != null
                ? Math.max(0, configuration.subagents().maxContinues())
                : 2;
    }

    /** Transfers a continuation and its resource cleanup to this invocation. Stale transfers are closed. */
    public void retain(final String id, final long invocation, final Runnable resume, final Runnable close) {
        Objects.requireNonNull(resume, "resume");
        Objects.requireNonNull(close, "close");
        admissionLock.lock();
        try {
            final var state = subagents.get(id);
            if (closed
                    || state == null
                    || state.invocation() != invocation
                    || state.terminalPending
                    || state.isCancelled()
                    || (state.isDone() && (!state.result().budgetExhausted() || state.continues() >= maxContinues()))) {
                runCleanup(close);
                return;
            }
            closeRetained(state);
            state.resume = resume;
            state.close = close;
            if (state.isDone()) {
                state.result = state.result().withInvocation(invocation, true);
                if (!state.collected) {
                    completedResults.put(id, new CompletedResult(state.parentSessionId(), state.result()));
                }
            }
        } finally {
            unlockAdmission();
        }
    }

    /** Atomically re-admits the same child; the continuation is invoked only after releasing admission. */
    public StartResult resume(final String parent, final String id, final long expectedInvocation) {
        final SubagentState state;
        final Runnable continuation;
        final long invocation;
        admissionLock.lock();
        try {
            state = get(parent, id).orElse(null);
            if (state == null) {
                return new StartResult(null, RefusalReason.NOT_RESUMABLE);
            }
            if (state.invocation() != expectedInvocation) {
                return new StartResult(null, RefusalReason.STALE_INVOCATION);
            }
            if (state.isCancelled()
                    || (state.spec().subagentScope() != null
                            && state.spec().subagentScope().parentCancelled().getAsBoolean())) {
                cancelState(state);
                return new StartResult(null, RefusalReason.PARENT_CANCELLED);
            }
            if (!state.isDone() || state.result() == null || !state.result().budgetExhausted()) {
                return new StartResult(null, RefusalReason.NOT_RESUMABLE);
            }
            if (state.continues() >= maxContinues()) {
                return new StartResult(null, RefusalReason.CONTINUATION_LIMIT);
            }
            if (state.resume == null || !state.result().resumable()) {
                return new StartResult(null, RefusalReason.NOT_RESUMABLE);
            }
            if (closed || !enabled(state.subagentBudget())) {
                return new StartResult(null, RefusalReason.DISABLED);
            }
            final var n = providerConcurrency(state.providerId());
            if (n == 1 && state.providerId().equals(state.rootProviderId)) {
                return new StartResult(null, RefusalReason.PROVIDER_FORBIDDEN);
            }
            if (!state.providerId().equals(state.rootProviderId) && rootProviderFull(state.rootProviderId)) {
                return new StartResult(null, RefusalReason.ROOT_PROVIDER_FULL);
            }
            final var counter = providerCounter(state.providerId());
            if (n > 0 && counter.get() >= n - foregroundSlots(state.providerId(), state.rootProviderId)) {
                return new StartResult(null, RefusalReason.PROVIDER_FULL);
            }
            final var budget = state.subagentBudget();
            if (budget != null && !budget.tryAcquire()) {
                return new StartResult(null, RefusalReason.SESSION_FULL);
            }
            state.sessionPermit = budget != null;
            if (budget != null) {
                retainedConcurrency.accumulateAndGet(budget.maxConcurrent(), Math::max);
            }
            state.providerPermit = n > 0;
            if (state.providerPermit) {
                counter.incrementAndGet();
            }
            reserveRootProvider(state);
            completedResults.remove(id);
            continuation = state.resume;
            invocation = state.reset();
        } finally {
            unlockAdmission();
        }
        try {
            continuation.run();
        } catch (final RuntimeException | Error failure) {
            complete(id, invocation, SubagentResult.error("Continuation failed: " + failure.getMessage(), null));
        }
        return new StartResult(state, null);
    }

    private void closeRetained(final SubagentState state) {
        final var close = takeRetained(state);
        if (close != null) {
            runCleanup(close);
        }
    }

    private Runnable takeRetained(final SubagentState state) {
        final var close = state.close;
        state.resume = null;
        state.close = null;
        return close;
    }

    private final ThreadLocal<ArrayList<Runnable>> deferredCleanup = new ThreadLocal<>();

    /** Retained cleanup can publish owner-gated events. Never invoke it under the admission lock. */
    private void unlockAdmission() {
        final var outermost = admissionLock.getHoldCount() == 1;
        final var callbacks = outermost ? deferredCleanup.get() : null;
        if (outermost) {
            deferredCleanup.remove();
        }
        admissionLock.unlock();
        if (callbacks != null) {
            callbacks.forEach(this::runCleanup);
        }
    }

    private void runCleanup(final Runnable close) {
        if (admissionLock.isHeldByCurrentThread()) {
            var callbacks = deferredCleanup.get();
            if (callbacks == null) {
                callbacks = new ArrayList<>();
                deferredCleanup.set(callbacks);
            }
            callbacks.add(close);
            return;
        }
        try {
            close.run();
        } catch (final RuntimeException failure) {
            LOGGER.warning("Sub-agent cleanup failed: " + failure.getMessage());
        }
    }

    @Override
    @Destroy
    public void close() {
        admissionLock.lock();
        try {
            closed = true;
            for (final var state : List.copyOf(subagents.values())) {
                cancelState(state);
            }
            subagents.clear();
            signalCompletion();
            completedResults.clear();
            resultDeliveries.clear();
            subagentTranscripts.clear();
            transcriptIdentities.clear();
        } finally {
            unlockAdmission();
        }
    }

    /** Cancels only a direct child owned by the supplied session. Missing owners fail closed. */
    public void cancel(final String parentSessionId, final String subagentId) {
        admissionLock.lock();
        try {
            if (get(parentSessionId, subagentId).isPresent()) {
                cancel(subagentId);
            }
        } finally {
            unlockAdmission();
        }
    }

    public void cancel(final String subagentId) {
        admissionLock.lock();
        try {
            final var state = subagents.get(subagentId);
            if (state != null) {
                cancelState(state);
            }
        } finally {
            unlockAdmission();
        }
    }

    private boolean cancelState(final SubagentState state) {
        final var changed = state.requestCancellation();
        if (!changed) {
            return false;
        }
        cancelByParentSession(state.childSessionId());
        if (!state.terminalPending && state.workers == 0) {
            finishAfterCleanup(state, null);
        }
        return changed;
    }

    /**
     * Latches the cancel of every sub-agent spawned by a session: called when that session's turn
     * ends on an interrupt. Pushing it here (rather than only letting children poll the parent
     * probe) matters because the UI resets its interrupt flag when the next turn starts, so a child
     * polling afterwards would never see the cancel.
     *
     * @return the number of sub-agents cancelled
     */
    public int cancelByParentSession(final String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0;
        }
        admissionLock.lock();
        try {
            var cancelled = 0;
            for (final var entry : List.copyOf(subagents.entrySet())) {
                if (parentSessionId.equals(entry.getValue().parentSessionId())) {
                    cancel(entry.getKey());
                    cancelled++;
                }
            }
            return cancelled;
        } finally {
            unlockAdmission();
        }
    }

    /** The effective (provider, model) a sub-agent runs on, captured by its runner at model-resolution time. */
    public record TranscriptIdentity(String provider, String model) {}

    /**
     * Records the effective (provider, model) tuple of a sub-agent, resolved by its runner when
     * the model routing is known. Lets {@link #transcriptOf} seed the transcript's default speaker
     * labels from what the child actually runs on (a {@code $provider/model} spawn may target a
     * provider different from the process-wide current one).
     */
    public void setTranscriptIdentity(final String subagentId, final String provider, final String model) {
        if (subagentId == null || subagentId.isBlank()) {
            return;
        }
        transcriptIdentities.put(subagentId, new TranscriptIdentity(provider, model));
    }

    /**
     * The effective (provider, model) a sub-agent runs on, previously recorded through
     * {@link #setTranscriptIdentity} by its runner once the model routing was resolved.
     * Empty when unknown (sub-agent not started yet, identity not resolved, or transcript dropped).
     */
    public Optional<TranscriptIdentity> identityOf(final String subagentId) {
        if (subagentId == null || subagentId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(transcriptIdentities.get(subagentId));
    }

    /**
     * The per-subagent transcript capture for the given id, lazily created. This
     * instance folds the subagent-tagged events (they are dropped from the parent
     * transcript) so the TUI can render the child conversation through
     * {@code /subagents <id>} without mixing two model voices in one pane. The default
     * speaker labels use the identity stored by {@link #setTranscriptIdentity} when known,
     * else an unknown identity until the runner resolves the routing.
     */
    public ConversationTranscript transcriptOf(final String subagentId) {
        return subagentTranscripts.computeIfAbsent(subagentId, id -> {
            final var t = new ConversationTranscript(true, mapper);
            if (speakerLabels != null) {
                final var ctx = transcriptContext(id, null, null);
                t.setLabels(speakerLabels.userLabel(ctx), speakerLabels.assistantLabel(ctx));
                t.setFeedbackLabelResolver((identity, user, at) -> {
                    final var captured = transcriptContext(id, identity, at);
                    return user ? speakerLabels.userLabel(captured) : speakerLabels.assistantLabel(captured);
                });
                t.setLabelResolver((identity, user) -> {
                    final var captured = transcriptContext(id, identity, null);
                    return user ? speakerLabels.userLabel(captured) : speakerLabels.assistantLabel(captured);
                });
            }
            return t;
        });
    }

    private SpeakerLabels.Ctx transcriptContext(final String id, final Message.Identity identity, final Long at) {
        final var latest = transcriptIdentities.get(id);
        final var state = subagents.get(id);
        return new SpeakerLabels.Ctx(
                        identity != null ? identity.model() : latest == null ? null : latest.model(),
                        identity != null ? identity.provider() : latest == null ? null : latest.provider(),
                        identity != null && identity.agent() != null
                                ? identity.agent()
                                : state == null ? null : state.profile(),
                        null,
                        state == null ? null : state.childSessionId(),
                        null)
                .at(at);
    }

    /** Drops the transient subagent captures that already completed; bounded by the LRU cleanup. */
    public void dropTranscript(final String subagentId) {
        subagentTranscripts.remove(subagentId);
        transcriptIdentities.remove(subagentId);
    }

    public Optional<SubagentResult> collect(final String subagentId) {
        return collectResult(null, subagentId, false);
    }

    /** One-shot collection of an owned direct child, including results whose state was evicted. */
    public Optional<SubagentResult> collect(final String parentSessionId, final String subagentId) {
        return collectResult(parentSessionId, subagentId, true);
    }

    /** Atomically chooses the single model-facing summary delivery for an owned invocation. */
    public boolean claimResultDelivery(final String parentSessionId, final String subagentId, final long invocation) {
        admissionLock.lock();
        try {
            final var receipt = resultDeliveries.get(subagentId);
            if (closed
                    || receipt == null
                    || receipt.claimed()
                    || receipt.invocation() != invocation
                    || parentSessionId == null
                    || !parentSessionId.equals(receipt.parentSessionId())) {
                return false;
            }
            resultDeliveries.put(subagentId, new ResultDelivery(parentSessionId, invocation, true));
            return true;
        } finally {
            unlockAdmission();
        }
    }

    private void rememberDelivery(final SubagentState state) {
        final var previous = resultDeliveries.remove(state.id());
        final var claimed = previous != null && previous.invocation() == state.invocation() && previous.claimed();
        resultDeliveries.put(state.id(), new ResultDelivery(state.parentSessionId(), state.invocation(), claimed));
        while (resultDeliveries.size() > Math.max(maxCompletedStates(), 1024)) {
            resultDeliveries.remove(resultDeliveries.keySet().iterator().next());
        }
    }

    private Optional<SubagentResult> collectResult(
            final String parentSessionId, final String subagentId, final boolean scoped) {
        if (subagentId == null || (scoped && (parentSessionId == null || parentSessionId.isBlank()))) {
            return Optional.empty();
        }
        admissionLock.lock();
        try {
            final var state = subagents.get(subagentId);
            if (state != null) {
                if ((scoped && !parentSessionId.equals(state.parentSessionId())) || !state.isDone()) {
                    return Optional.empty();
                }
                if (state.collected) {
                    return Optional.empty();
                }
                state.collected = true;
                if (state.result() == null || !state.result().budgetExhausted()) {
                    subagents.remove(subagentId, state);
                }
                completedResults.remove(subagentId);
                return Optional.ofNullable(state.result());
            }
            final var cached = completedResults.get(subagentId);
            if (cached == null || (scoped && !parentSessionId.equals(cached.parentSessionId()))) {
                return Optional.empty();
            }
            completedResults.remove(subagentId);
            return Optional.ofNullable(cached.result());
        } finally {
            unlockAdmission();
        }
    }

    /** Looks up only direct children; null/blank sessions never grant global access. */
    public Optional<SubagentState> get(final String parentSessionId, final String subagentId) {
        if (parentSessionId == null || parentSessionId.isBlank() || subagentId == null) {
            return Optional.empty();
        }
        return get(subagentId).filter(state -> parentSessionId.equals(state.parentSessionId()));
    }

    public List<SubagentState> listActive(final String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        admissionLock.lock();
        try {
            return subagents.values().stream()
                    .filter(state -> parentSessionId.equals(state.parentSessionId())
                            && (!state.isDone() || state.terminalPending))
                    .toList();
        } finally {
            unlockAdmission();
        }
    }

    public Optional<SubagentState> get(final String subagentId) {
        return Optional.ofNullable(subagents.get(subagentId));
    }

    public List<SubagentState> listActive() {
        return subagents.values().stream().filter(s -> !s.isDone()).toList();
    }

    /** Every tracked subagent of a parent session (running and recently completed). */
    public List<SubagentState> listAll(final String parentSessionId) {
        return subagents.values().stream()
                .filter(s -> parentSessionId == null || parentSessionId.equals(s.parentSessionId()))
                .sorted((a, b) -> Long.compare(a.startedAt(), b.startedAt()))
                .toList();
    }

    /** Exact ids are global; otherwise exact names are resolved within the parent session. */
    public List<SubagentState> resolve(final String parentSessionId, final String reference) {
        if (reference == null || reference.isBlank()) {
            return List.of();
        }
        final var byId = get(reference);
        if (byId.isPresent()) {
            return List.of(byId.get());
        }
        return listAll(parentSessionId).stream()
                .filter(state -> reference.equals(state.name()))
                .toList();
    }

    /** Sorted, unique ids and nonblank names of running and completed children. */
    public List<String> completionCandidates(final String parentSessionId) {
        return listAll(parentSessionId).stream()
                .flatMap(state -> Stream.of(state.id(), state.name()))
                .filter(value -> value != null && !value.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    /** Shared diagnostic for an unknown or ambiguous selection. */
    public String selectionError(final String reference, final List<SubagentState> matches) {
        if (matches.isEmpty()) {
            return "Unknown subagent: " + reference;
        }
        return "Ambiguous subagent: " + reference + ". Use an id: "
                + matches.stream().map(SubagentState::id).sorted().collect(joining(", "));
    }

    /** The number of in-flight sub-agents on a provider (informational; 0 for unknown ids). */
    public int providerActive(final String providerId) {
        final var counter = providerSubagents.get(providerKey(providerId));
        return counter == null ? 0 : counter.get();
    }

    private final AtomicInteger retainedConcurrency = new AtomicInteger();

    /**
     * Safety guard: maximum completed states retained before LRU eviction. Scale with the largest
     * admitted session cap, including provider overrides, without evicting on a provider switch.
     */
    private int maxCompletedStates() {
        return (int) Math.min(
                Integer.MAX_VALUE, Math.max(3L, Math.max(sessionMaxConcurrent, retainedConcurrency.get()) * 3L));
    }

    private void cleanup() {
        // Evict oldest completed states when exceeding maxCompletedStates()
        final var completed = subagents.values().stream()
                .filter(SubagentState::isDone)
                .sorted((a, b) -> Long.compare(a.completionOrder, b.completionOrder))
                .toList();
        final var toRemove = completed.size() - maxCompletedStates();
        if (toRemove > 0) {
            for (int i = 0; i < toRemove; i++) {
                final var state = completed.get(i);
                closeRetained(state);
                if (state.result() != null) {
                    state.result = state.result().withInvocation(state.invocation(), false);
                    if (completedResults.containsKey(state.id())) {
                        completedResults.put(state.id(), new CompletedResult(state.parentSessionId(), state.result()));
                    }
                }
                subagents.remove(state.id());
            }
        }
    }

    public static final class SubagentState {
        /** Session key owned by this child, also used to route deliveries from its descendants. */
        public String childSessionId() {
            return parentSessionId() + "-subagent-" + id();
        }

        private final String id;
        private final AgentRunSpec spec;
        private final long startedAt;
        private final String rootProviderId;
        private volatile SubagentResult result;
        private volatile boolean cancelled;
        private volatile boolean done;
        private volatile long completedAt;
        private volatile long invocation = 1;
        private volatile int continues;
        private SubagentRegistry owner;
        private SubagentBudget admittedBudget;
        // Guarded by the owning registry's admission lock.
        private boolean providerPermit;
        private boolean rootProviderPermit;
        private boolean sessionPermit;
        private boolean collected;
        private long completionOrder;
        private Runnable resume;
        private Runnable close;
        private boolean terminalPending;
        private int workers;

        public SubagentState(final String id, final String parentSessionId, final String task, final long startedAt) {
            this(id, new AgentRunSpec(parentSessionId, task, null, null, null, null, null, null), startedAt);
        }

        public SubagentState(
                final String id,
                final String parentSessionId,
                final String task,
                final String name,
                final long startedAt) {
            this(id, new AgentRunSpec(parentSessionId, task, name, null, null, null, null, null), startedAt);
        }

        public SubagentState(
                final String id,
                final String parentSessionId,
                final String task,
                final String name,
                final long startedAt,
                final String model) {
            this(id, new AgentRunSpec(parentSessionId, task, name, null, model, null, null, null), startedAt);
        }

        public SubagentState(final String id, final AgentRunSpec spec, final long startedAt) {
            this(id, spec, startedAt, spec.providerId());
        }

        SubagentState(final String id, final AgentRunSpec spec, final long startedAt, final String providerId) {
            this(id, spec, startedAt, providerId, spec.subagentBudget(), providerId);
        }

        private SubagentState(
                final String id,
                final AgentRunSpec spec,
                final long startedAt,
                final String providerId,
                final SubagentBudget budget,
                final String rootProviderId) {
            this.id = id;
            this.spec = providerId == null
                    ? spec
                    : new AgentRunSpec(
                            spec.parentSessionId(),
                            spec.task(),
                            spec.name(),
                            spec.profile(),
                            spec.model(),
                            spec.maxTurns(),
                            spec.allowedTools(),
                            spec.parentAllowedTools(),
                            providerId,
                            budget == null ? spec.subagentBudget() : budget,
                            spec.admittedModel(),
                            spec.subagentScope(),
                            spec.admittedProfile());
            this.startedAt = startedAt;
            this.rootProviderId = rootProviderId;
        }

        public String id() {
            return id;
        }

        public String parentSessionId() {
            return spec.parentSessionId();
        }

        public String task() {
            return spec.task();
        }

        public String name() {
            return spec.name();
        }

        /** The raw model reference requested via {@code spawn_subagent model=}, or {@code null} when none was requested. */
        public String model() {
            return spec.model();
        }

        public EffectiveAgentModel admittedModel() {
            return spec.admittedModel();
        }

        public String profile() {
            return spec.profile();
        }

        public Integer maxTurns() {
            return spec.maxTurns();
        }

        public Set<String> allowedTools() {
            return spec.allowedTools();
        }

        public Set<String> parentAllowedTools() {
            return spec.parentAllowedTools();
        }

        /** The provider the sub-agent was admitted against (stable counter key), or null. */
        public String providerId() {
            return spec.providerId();
        }

        /** The spawning session's budget this child holds a permit of, or null. */
        public SubagentBudget subagentBudget() {
            return owner == null ? spec.subagentBudget() : admittedBudget;
        }

        public AgentRunSpec spec() {
            return spec;
        }

        public long startedAt() {
            return startedAt;
        }

        public long completedAt() {
            return completedAt;
        }

        public long invocation() {
            return invocation;
        }

        public int continues() {
            return continues;
        }

        private synchronized long reset() {
            invocation++;
            continues++;
            result = null;
            completedAt = 0;
            collected = false;
            done = false;
            return invocation;
        }

        public boolean complete(final SubagentResult result) {
            return owner == null
                    ? completeLocal(result.withInvocation(invocation, false))
                    : owner.complete(id, invocation, result);
        }

        private synchronized boolean completeLocal(final SubagentResult result) {
            if (done) {
                return false;
            }
            this.result = result;
            this.done = true;
            this.completedAt = System.currentTimeMillis();
            notifyAll();
            return true;
        }

        public boolean cancel() {
            if (owner == null) {
                return cancelLocal();
            }
            owner.admissionLock.lock();
            try {
                return owner.cancelState(this);
            } finally {
                owner.unlockAdmission();
            }
        }

        private synchronized boolean cancelLocal() {
            if (!requestCancellation()) {
                return false;
            }
            publishCancellation();
            return true;
        }

        private synchronized boolean requestCancellation() {
            if (cancelled || (done && result != null && !result.budgetExhausted())) {
                return false;
            }
            this.cancelled = true;
            return true;
        }

        private synchronized void publishCancellation() {
            if (result != null) {
                result = result.withInvocation(invocation, false);
            }
            this.done = true;
            this.completedAt = System.currentTimeMillis();
            notifyAll();
        }

        public synchronized SubagentResult awaitResult() throws InterruptedException {
            while (!done) {
                wait();
            }
            return result;
        }

        public boolean isDone() {
            return done;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public SubagentResult result() {
            return result;
        }
    }

    public static final class SubagentResult {
        public enum Status {
            SUCCEEDED,
            FAILED,
            CANCELLED,
            BUDGET_EXHAUSTED
        }

        private final String summary;
        private final String fullConversation;
        private final List<String> artifacts;
        private final Status status;
        private final String error;
        private final long invocation;
        private final boolean resumable;

        private SubagentResult(
                final String summary,
                final String fullConversation,
                final List<String> artifacts,
                final Status status,
                final String error) {
            this(summary, fullConversation, artifacts, status, error, 1, false);
        }

        private SubagentResult(
                final String summary,
                final String fullConversation,
                final List<String> artifacts,
                final Status status,
                final String error,
                final long invocation,
                final boolean resumable) {
            this.summary = bounded(summary, 16_384);
            this.fullConversation = bounded(fullConversation, 65_536);
            this.artifacts = artifacts == null
                    ? List.of()
                    : artifacts.stream()
                            .limit(128)
                            .map(artifact -> bounded(Objects.requireNonNull(artifact, "artifact"), 4_096))
                            .toList();
            this.status = status;
            this.error = bounded(error, 16_384);
            this.invocation = invocation;
            this.resumable = resumable;
        }

        private static String bounded(final String value, final int limit) {
            return value == null || value.length() <= limit ? value : value.substring(0, limit);
        }

        public long invocation() {
            return invocation;
        }

        public boolean resumable() {
            return resumable;
        }

        public SubagentResult withInvocation(final long invocation, final boolean resumable) {
            return new SubagentResult(summary, fullConversation, artifacts, status, error, invocation, resumable);
        }

        public static SubagentResult success(
                final String summary, final String fullConversation, final List<String> artifacts) {
            return new SubagentResult(summary, fullConversation, artifacts, Status.SUCCEEDED, null);
        }

        public static SubagentResult error(final String error, final String fullConversation) {
            return new SubagentResult(null, fullConversation, List.of(), Status.FAILED, error);
        }

        /**
         * The sub-agent stopped on a cancel (parent interrupt or an explicit
         * {@code cancel_subagent}) instead of failing: the parent transcript must render it as a
         * cancellation, not as a red "Subagent failed" card.
         */
        public static SubagentResult cancelled(final String fullConversation) {
            return cancelled(null, fullConversation);
        }

        public static SubagentResult cancelled(final String summary, final String fullConversation) {
            return new SubagentResult(summary, fullConversation, List.of(), Status.CANCELLED, "Sub-agent cancelled");
        }

        public static SubagentResult budgetExhausted(final String fullConversation, final String message) {
            return budgetExhausted(null, fullConversation, List.of(), message);
        }

        public static SubagentResult budgetExhausted(
                final String summary,
                final String fullConversation,
                final List<String> artifacts,
                final String message) {
            return new SubagentResult(summary, fullConversation, artifacts, Status.BUDGET_EXHAUSTED, message);
        }

        public String summary() {
            return summary;
        }

        public String fullConversation() {
            return fullConversation;
        }

        public List<String> artifacts() {
            return artifacts;
        }

        public boolean success() {
            return status == Status.SUCCEEDED;
        }

        public boolean cancelled() {
            return status == Status.CANCELLED;
        }

        public Status status() {
            return status;
        }

        public boolean budgetExhausted() {
            return status == Status.BUDGET_EXHAUSTED;
        }

        public String error() {
            return error;
        }
    }
}
