/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClientConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.llm.ProviderConcurrencyGates;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.btw.BtwAnswerer;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.TaskToolEvidence;
import io.yupiik.ia.agent.core.tools.TurnToolResources;
import io.yupiik.ia.agent.core.tools.builtin.ApplyPatchTool;
import io.yupiik.ia.agent.core.tools.builtin.CheckSubagentsTool;
import io.yupiik.ia.agent.core.tools.builtin.EditFileTool;
import io.yupiik.ia.agent.core.tools.builtin.GlobTool;
import io.yupiik.ia.agent.core.tools.builtin.GrepTool;
import io.yupiik.ia.agent.core.tools.builtin.ListSubagentOptionsTool;
import io.yupiik.ia.agent.core.tools.builtin.ReadFileTool;
import io.yupiik.ia.agent.core.tools.builtin.SpawnSubagentTool;
import io.yupiik.ia.agent.core.tools.builtin.WriteFileTool;
import io.yupiik.ia.agent.core.wiring.OpenCodeHttpClient;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Explicit foreground capability ceiling. Every provider exchange owns and drains its HTTP transport. */
public class BestieForegroundResources implements BestieForegroundOwnership.TerminationVerifier {
    private final ChatClient chatClient;
    private final CodingAgentConfiguration configuration;
    private final JsonMapper mapper;
    private final ProviderManager providers;
    private final Clock clock;
    private final ProviderConcurrencyGates gates;
    private final SessionRuntimeFactory runtimes;
    private final Supplier<List<String>> toolCeiling;
    private final Supplier<Path> scratch;
    private final Supplier<AgentMode> modeCeiling;
    private final List<EmbeddedTool> childControls;
    private final Map<Key, Scope> scopes = new ConcurrentHashMap<>();

    /** Weakly consistent local owner facts only. No gate acquisition, filesystem/provider IO or drain probes. */
    public List<Map<String, Object>> activitySnapshot() {
        return scopes.entrySet().stream()
                .limit(256)
                .map(entry -> {
                    final var scope = entry.getValue();
                    final var runtime = scope.runtime;
                    final var active = runtime != null && runtime.loop().hasActiveExecution();
                    final var fields = new LinkedHashMap<String, Object>();
                    fields.put("sessionId", entry.getKey().session());
                    fields.put("generation", entry.getKey().generation());
                    fields.put("observedAt", clock.instant().toString());
                    fields.put("lastChangedAt", scope.changedAt.toString());
                    fields.put("heartbeatAt", null);
                    fields.put("quality", "local-owner-snapshot");
                    fields.put(
                            "status",
                            scope.closing
                                    ? "closing-not-termination-proof"
                                    : scope.retired ? "retired" : active ? "active" : "idle");
                    fields.put(
                            "stage",
                            scope.exchanges.isEmpty() ? active ? "execution" : "idle" : "provider-or-transport-drain");
                    fields.put("cancelRequested", scope.observedCancellation ? true : null);
                    fields.put("closureRequested", scope.closing);
                    fields.put("cancellationScope", "observed-provider-probe; null-is-unknown-not-false");
                    fields.put("provider", scope.client.selected.settings().providerId());
                    fields.put("model", scope.client.selected.settings().model());
                    fields.put("mode", scope.mode.name());
                    fields.put("tools", scope.tools.stream().sorted().toList());
                    fields.put("contextTokenLimit", scope.contextLimit > 0 ? scope.contextLimit : null);
                    fields.put("outputTokenLimit", scope.outputLimit > 0 ? scope.outputLimit : null);
                    fields.put("iterationLimit", configuration.llm().maxIterations());
                    fields.put("activeTools", scope.evidence.snapshot().active());
                    fields.put("ownedTransports", scope.exchanges.size());
                    return (Map<String, Object>) fields;
                })
                .toList();
    }

    public BestieForegroundResources(
            final ChatClient chatClient,
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ProviderManager providers,
            final Clock clock,
            final ProviderConcurrencyGates gates,
            final SessionRuntimeFactory runtimes) {
        this(chatClient, configuration, mapper, providers, clock, gates, runtimes, List::of, () -> {
            throw new IllegalStateException("No foreground scratch allocator");
        });
    }

    public BestieForegroundResources(
            final ChatClient chatClient,
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ProviderManager providers,
            final Clock clock,
            final ProviderConcurrencyGates gates,
            final SessionRuntimeFactory runtimes,
            final Supplier<List<String>> toolCeiling,
            final Supplier<Path> scratch) {
        this(
                chatClient,
                configuration,
                mapper,
                providers,
                clock,
                gates,
                runtimes,
                toolCeiling,
                scratch,
                () -> AgentMode.PLAN,
                List.of());
    }

    public BestieForegroundResources(
            final ChatClient chatClient,
            final CodingAgentConfiguration configuration,
            final JsonMapper mapper,
            final ProviderManager providers,
            final Clock clock,
            final ProviderConcurrencyGates gates,
            final SessionRuntimeFactory runtimes,
            final Supplier<List<String>> toolCeiling,
            final Supplier<Path> scratch,
            final Supplier<AgentMode> modeCeiling,
            final List<EmbeddedTool> childControls) {
        this.chatClient = Objects.requireNonNull(chatClient, "chatClient");
        this.configuration = configuration;
        this.mapper = mapper;
        this.providers = providers;
        this.clock = clock;
        this.gates = gates;
        this.runtimes = runtimes;
        this.toolCeiling = Objects.requireNonNull(toolCeiling);
        this.scratch = Objects.requireNonNull(scratch);
        this.modeCeiling = Objects.requireNonNull(modeCeiling);
        this.childControls = List.copyOf(childControls);
        if (this.childControls.stream()
                        .anyMatch(tool -> tool.getClass() != SpawnSubagentTool.class
                                && tool.getClass() != CheckSubagentsTool.class
                                && tool.getClass() != ListSubagentOptionsTool.class
                                && tool.getClass() != BestieTaskTool.class)
                || this.childControls.stream()
                                .map(EmbeddedTool::name)
                                .distinct()
                                .count()
                        != this.childControls.size()) {
            throw new IllegalArgumentException("Foreground requires exact product controls");
        }
    }

    public void validate(final BestieForegroundSessions.Selection selection) {
        if (selection.sandboxOverride() != null) {
            throw new IllegalArgumentException("unsupported-capability: foreground sandbox override");
        }
        final var settings = selection.settings();
        if (settings.providerId() == null
                || providers.providers().stream()
                        .noneMatch(p -> settings.providerId().equals(p.id()))
                || settings.model() == null
                || settings.model().isBlank()
                || settings.model().startsWith("$")
                || !settings.model().equals(settings.model().trim())) {
            throw new IllegalArgumentException("Foreground requires an exact configured provider and literal model");
        }
        if (configuration.hooks() != null
                && configuration.hooks().hooks() != null
                && !configuration.hooks().hooks().isEmpty()) {
            throw new IllegalArgumentException("unsupported-capability: foreground conversation cannot run hooks");
        }
    }

    private Set<String> currentTools() {
        final var names = List.copyOf(Objects.requireNonNull(toolCeiling.get(), "foreground tool ceiling"));
        final var allowed = currentMode() == AgentMode.BUILD
                ? Set.of(
                        "read",
                        "glob",
                        "grep",
                        "write_file",
                        "edit_file",
                        "apply_patch",
                        "bestie_tasks",
                        "spawn_subagent",
                        "check_subagents",
                        "list_subagent_options")
                : Set.of("read", "glob", "grep", "spawn_subagent", "check_subagents", "list_subagent_options");
        if (!allowed.containsAll(names) || Set.copyOf(names).size() != names.size()) {
            throw new IllegalArgumentException("Unsupported foreground tool ceiling");
        }
        return Set.copyOf(names);
    }

    private AgentMode currentMode() {
        return Objects.requireNonNull(modeCeiling.get(), "foreground mode ceiling");
    }

    private Path controllerHome() {
        try {
            return Path.of(configuration.resolveStorageHome()).toRealPath();
        } catch (final IOException unavailable) {
            throw new UncheckedIOException("Cannot establish controller storage identity", unavailable);
        }
    }

    public SessionRuntime create(
            final String session,
            final long generation,
            final BestieForegroundSessions.Selection selection,
            final CanonicalKnowledgeAccess.Selection knowledge) {
        validate(selection);
        if (!(knowledge.access() instanceof ServiceAdmissionGate.Bound bound)) {
            throw new IllegalArgumentException("Foreground resource requires its home admission authority");
        }
        return bound.serviceGate()
                .admitted(() -> createAdmitted(session, generation, selection, knowledge, bound.serviceGate()));
    }

    private SessionRuntime createAdmitted(
            final String session,
            final long generation,
            final BestieForegroundSessions.Selection selection,
            final CanonicalKnowledgeAccess.Selection knowledge,
            final ServiceAdmissionGate gate) {
        final var key = new Key(session, generation);
        final var scope = new Scope(selection, knowledge, gate, currentTools(), currentMode());
        final var previous = scopes.putIfAbsent(key, scope);
        if (previous != null) {
            if (!previous.proven() || !previous.retired) {
                throw new IllegalStateException("Foreground resources still owned by the previous runtime");
            }
            if (!scopes.replace(key, previous, scope)) {
                throw new IllegalStateException("Foreground runtime replacement raced");
            }
        }
        Path preparedScratch = null;
        try {
            final var persona =
                    selection.profile() == null ? null : selection.profile().prompt();
            if (scope.tools.isEmpty()) {
                scope.runtime = runtimes.createForegroundConversation(
                        session, selection.workdir(), scope.client, knowledge, persona);
            } else {
                final var workdir = selection.workdir();
                final var home = controllerHome();
                if (home.startsWith(workdir) || workdir.startsWith(home)) {
                    throw new IllegalArgumentException("Foreground tool workspace overlaps controller storage");
                }
                // The trusted allocator must return a newly created, exclusively owned empty scope.
                preparedScratch = Objects.requireNonNull(scratch.get(), "fresh foreground scratch");
                final var policy = new TaskSandboxPolicy(
                        UUID.randomUUID().toString(),
                        scope.mode,
                        workdir,
                        workdir,
                        preparedScratch,
                        scope.tools,
                        List.of(new SandboxFilesystemConfiguration(
                                List.of(workdir.toString()),
                                scope.mode == AgentMode.BUILD ? List.of(workdir.toString()) : List.of(),
                                List.of(),
                                List.of())),
                        List.of(),
                        false);
                final var tools = scope.tools.stream()
                        .sorted()
                        .map(name -> switch (name) {
                            case "read" -> (EmbeddedTool) new ReadFileTool(configuration);
                            case "glob" -> (EmbeddedTool) new GlobTool(configuration);
                            case "grep" -> (EmbeddedTool) new GrepTool(configuration);
                            case "write_file" -> (EmbeddedTool) new WriteFileTool();
                            case "edit_file" -> (EmbeddedTool) new EditFileTool();
                            case "apply_patch" -> (EmbeddedTool) new ApplyPatchTool(configuration);
                            case "spawn_subagent", "check_subagents", "list_subagent_options", "bestie_tasks" ->
                                childControls.stream()
                                        .filter(tool -> tool.name().equals(name))
                                        .findFirst()
                                        .orElseThrow(() -> new IllegalArgumentException(
                                                "Foreground product control is unavailable"));
                            default -> throw new IllegalArgumentException("Unsupported foreground tool");
                        })
                        .toList();
                if (scope.tools.contains("bestie_tasks")) {
                    scope.runtime = runtimes.createForegroundManaged(
                            session,
                            scope.client,
                            knowledge,
                            persona,
                            tools,
                            tools.stream()
                                    .filter(tool -> tool.getClass() == BestieTaskTool.class)
                                    .toList(),
                            policy,
                            scope::admitOperation,
                            scope.evidence,
                            scope.delegating());
                } else if (scope.delegating()) {
                    scope.runtime = runtimes.createForegroundDelegating(
                            session,
                            scope.client,
                            knowledge,
                            persona,
                            tools,
                            policy,
                            scope::admitOperation,
                            scope.evidence);
                } else {
                    scope.runtime = runtimes.createForegroundLocal(
                            session,
                            scope.client,
                            knowledge,
                            persona,
                            tools,
                            policy,
                            scope::admitOperation,
                            scope.evidence);
                }
            }
            return scope.runtime;
        } catch (final RuntimeException | Error failure) {
            scope.retired = true;
            if (preparedScratch != null && scope.runtime == null) {
                try {
                    // Never recursively remove a root, sibling, nonempty or borrowed workspace.
                    Files.deleteIfExists(preparedScratch);
                } catch (final IOException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    @Override
    public boolean allResourcesTerminated(final String session, final long generation) {
        final var scope = scopes.get(new Key(session, generation));
        return scope != null && scope.proven();
    }

    @Override
    public void ownTurn(final String session, final long generation, final TurnToolResources resources) {
        final var scope = Objects.requireNonNull(scopes.get(new Key(session, generation)), "foreground scope");
        scope.lock.lock();
        try {
            scope.turns.removeIf(TurnToolResources::drained);
            scope.turns.add(Objects.requireNonNull(resources));
        } finally {
            scope.lock.unlock();
        }
    }

    /** Trusted entry hook for an explicit idle side turn, never an ordinary backend fallback. */
    public CompletionStage<BtwAnswerer.BtwAnswer> ask(
            final BestieForegroundSessions.Turn turn,
            final BtwAnswerer answerer,
            final String question,
            final BooleanSupplier cancelled) {
        final var scope = Objects.requireNonNull(
                scopes.get(new Key(turn.knowledge().session(), turn.generation())), "foreground scope");
        if (scope.runtime != turn.runtime()) {
            throw new IllegalArgumentException("Side question belongs to a different foreground runtime");
        }
        scope.admitOperation();
        return answerer.askPinned(
                question,
                scope.runtime,
                turn.knowledge(),
                scope.client,
                scope.evidence,
                scope::admitOperation,
                cancelled);
    }

    /** Deliberate human auxiliary dispatch. Never invoked as an ordinary provider fallback. */
    public CompletionStage<BtwAnswerer.BtwAnswer> askSideQuestion(
            final String session,
            final BestieForegroundSessions.SideQuestion question,
            final BtwAnswerer answerer,
            final String input,
            final BooleanSupplier cancelled) {
        final var scope =
                Objects.requireNonNull(scopes.get(new Key(session, question.generation())), "foreground scope");
        if (scope.runtime != question.runtime()) {
            throw new IllegalArgumentException("Side question belongs to another runtime");
        }
        final Runnable admission = () -> scope.gate.admitted(() -> {
            question.knowledge().checkActive();
            scope.admitOperation();
            return null;
        });
        admission.run();
        return answerer.askPinnedSide(
                        input,
                        scope.runtime,
                        question.knowledge(),
                        question.id(),
                        question.history(),
                        question.evidence()::append,
                        question.resources(),
                        new ScopedClient(scope, scope.client.selected, question.knowledge(), question.resources()),
                        scope.evidence,
                        admission,
                        cancelled)
                .thenApply(answer -> scope.gate.admitted(() -> {
                    question.knowledge().checkActive();
                    if (cancelled.getAsBoolean()) {
                        throw new IllegalStateException("Side question cancelled before disclosure");
                    }
                    return answer;
                }));
    }

    @Override
    public void retire(final String session, final long generation) {
        final var scope = scopes.get(new Key(session, generation));
        if (scope != null) {
            scope.changedAt = clock.instant();
            scope.retired = true; // fence future transport admission before close/verification
            scope.closing = true;
            scope.evidence.close();
            for (final var exchange : List.copyOf(scope.exchanges.keySet())) {
                try {
                    exchange.close();
                    if (exchange.terminated()) {
                        scope.exchanges.remove(exchange);
                    }
                } catch (final RuntimeException unconfirmed) {
                    // Keep the exact generation's resource debt for the existing verifier.
                }
            }
        }
    }

    @Override
    public void release(final String session, final long generation) {
        final var key = new Key(session, generation);
        final var scope = scopes.get(key);
        if (scope != null && scope.retired && scope.proven()) {
            scopes.remove(key, scope);
        }
    }

    /** Owns the derived private client and its transport, borrowing the application collaborators. */
    protected Exchange openExchange() {
        final var transport = new OpenCodeHttpClient(HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        final ChatClient client;
        try {
            client = Objects.requireNonNull(
                    chatClient.forForegroundClient(
                            new ExtendedHttpClient(new ExtendedHttpClientConfiguration().setDelegate(transport))),
                    "private client");
        } catch (final RuntimeException | Error failure) {
            final var interrupted = Thread.interrupted();
            try {
                transport.shutdownNow();
                transport.close();
            } catch (final RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            throw failure;
        }
        return new Exchange() {
            @Override
            public ChatClient client() {
                return client;
            }

            @Override
            public void close() {
                final var interrupted = Thread.interrupted();
                try {
                    try {
                        client.close();
                    } finally {
                        transport.shutdownNow();
                        transport.close();
                    }
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public boolean terminated() {
                return transport.isTerminated();
            }
        };
    }

    /** Product transport extension point; close must drain, not just request cancellation. */
    public interface Exchange extends AutoCloseable {
        ChatClient client();

        boolean terminated();

        @Override
        void close();
    }

    private record Key(String session, long generation) {}

    private final class Scope {
        private final ServiceAdmissionGate gate;
        private final ReentrantLock lock = new ReentrantLock();
        private final Map<Exchange, Boolean> exchanges = new ConcurrentHashMap<>();
        private final ScopedClient client;
        private final Set<String> tools;
        private final AgentMode mode;
        private final TaskToolEvidence evidence = new TaskToolEvidence();
        private final Set<TurnToolResources> turns = ConcurrentHashMap.newKeySet();
        private volatile SessionRuntime runtime;
        private volatile boolean retired;
        private volatile boolean closing;
        private volatile boolean observedCancellation;
        private volatile Instant changedAt;
        private final int contextLimit;
        private final int outputLimit;

        private Scope(
                final BestieForegroundSessions.Selection selection,
                final CanonicalKnowledgeAccess.Selection knowledge,
                final ServiceAdmissionGate gate,
                final Set<String> tools,
                final AgentMode mode) {
            this.gate = gate;
            this.tools = Set.copyOf(tools);
            this.mode = mode;
            this.changedAt = clock.instant();
            final var provider = providers.providers().stream()
                    .filter(candidate -> selection.settings().providerId().equals(candidate.id()))
                    .findFirst()
                    .orElseThrow();
            contextLimit = provider.contextWindow();
            outputLimit = provider.outputTokens();
            client = new ScopedClient(this, selection, knowledge, null);
        }

        private void checkTools() {
            gate.requireOpen();
            final Set<String> current;
            try {
                current = currentTools();
            } catch (final RuntimeException unavailable) {
                retired = true;
                throw unavailable;
            }
            if (retired || !tools.equals(current) || mode != currentMode()) {
                retired = true; // Restoring old configuration cannot revive an observed revoked generation.
                throw new IllegalStateException("Foreground capability ceiling changed; replace the runtime");
            }
        }

        /**
         * The successful ceiling comparison under the home gate is the admission point shared
         * with configuration publication, not merely a preflight. The following synchronous
         * invocation may finish even if configuration is revoked after this method returns
         * (including before its body is scheduled). No gate is retained across tool/provider IO.
         */
        private void admitOperation() {
            gate.admitted(() -> {
                checkTools();
                if (runtime != null) {
                    runtime.sandbox().checkActive();
                }
                return null;
            });
        }

        private boolean proven() {
            if (!lock.tryLock()) {
                return false;
            }
            try {
                // Local body receipts and each explicit turn's descendant/resource receipts are
                // independent proof. Neither a returned control tool nor a cancelled Future drains children.
                // An idle mandatory sandbox is deliberately persistent, NOT terminally drained.
                return evidence.snapshot().active() == 0
                        && turns.stream().allMatch(TurnToolResources::drained)
                        && (!closing || evidence.snapshot().executionStopped())
                        && (runtime == null || (!runtime.loop().hasActiveExecution() && sandboxProven()))
                        && exchanges.entrySet().stream()
                                .allMatch(e -> e.getValue() && e.getKey().terminated());
            } finally {
                lock.unlock();
            }
        }

        private boolean sandboxProven() {
            if (tools.isEmpty()) {
                return true;
            }
            if (closing) {
                return runtime.sandbox().resourcesDrained();
            }
            return delegating()
                    ? SessionRuntimeFactory.foregroundDelegatingIdle(runtime)
                    : SessionRuntimeFactory.foregroundLocalIdle(runtime);
        }

        private boolean delegating() {
            return tools.stream()
                    .anyMatch(Set.of("spawn_subagent", "check_subagents", "list_subagent_options")::contains);
        }
    }

    private final class ScopedClient extends ChatClient {
        private final Scope scope;
        private final BestieForegroundSessions.Selection selected;
        private final CanonicalKnowledgeAccess.Selection knowledge;
        private final TurnToolResources auxiliaryResources;

        private ScopedClient(
                final Scope scope,
                final BestieForegroundSessions.Selection selected,
                final CanonicalKnowledgeAccess.Selection knowledge,
                final TurnToolResources auxiliaryResources) {
            // The delegate owns provider observations. This scope wrapper must not emit them twice.
            super(configuration, mapper, providers, clock, null, null, null, null, null, null, List.of(), gates, null);
            this.scope = scope;
            this.selected = selected;
            this.knowledge = knowledge;
            this.auxiliaryResources = auxiliaryResources;
        }

        @Override
        public Message stream(
                final ChatCompletionRequest request,
                final Consumer<PauseEvent> pauses,
                final Consumer<LlmStreamEvent> deltas,
                final BooleanSupplier cancelled)
                throws IOException, InterruptedException {
            final var exact = exactRequest(request);
            final var fenced = cancellation(cancelled);
            return exchange(exact, fenced, client -> client.stream(exact, pauses, deltas, fenced));
        }

        private BooleanSupplier cancellation(final BooleanSupplier requested) {
            if (auxiliaryResources == null) {
                return () -> {
                    final var cancelled = requested.getAsBoolean();
                    if (cancelled) {
                        scope.observedCancellation = true;
                    }
                    return cancelled;
                };
            }
            return () -> {
                if (requested.getAsBoolean()) {
                    scope.observedCancellation = true;
                    return true;
                }
                if (scope.retired) {
                    return true;
                }
                try {
                    scope.gate.admitted(() -> {
                        knowledge.checkActive();
                        scope.admitOperation();
                        return null;
                    });
                    return false;
                } catch (final RuntimeException revoked) {
                    return true; // Also fences a private client's queued provider admission.
                }
            };
        }

        private ChatCompletionRequest exactRequest(final ChatCompletionRequest request) {
            if (!scope.delegating() || request.settings() == null) {
                return request;
            }
            final var literal = BestieForegroundRoutes.literalModel(request.settings());
            if (!selected.settings().equals(request.settings().withModel(literal))
                    || !(Objects.equals(request.model(), literal)
                            || Objects.equals(
                                    request.model(), request.settings().model()))) {
                throw new IllegalArgumentException("Child request differs from the retained foreground route");
            }
            return new ChatCompletionRequest(
                    literal,
                    request.messages(),
                    request.temperature(),
                    request.topP(),
                    request.stream(),
                    request.tools(),
                    request.toolChoice(),
                    request.maxTokens(),
                    request.reasoningEffort(),
                    request.others(),
                    request.sessionId(),
                    selected.settings());
        }

        private <T> T exchange(
                final ChatCompletionRequest request, final BooleanSupplier cancelled, final ExchangeCall<T> operation)
                throws IOException, InterruptedException {
            {
                knowledge.checkActive();
                validate(selected);
                if (cancelled.getAsBoolean()) {
                    throw new InterruptedException("Foreground exchange cancelled before construction");
                }
                if (scope.retired
                        || !selected.settings().equals(request.settings())
                        || !selected.settings().model().equals(request.model())
                        || (request.tools() != null
                                && request.tools().stream()
                                        .anyMatch(tool -> tool.function() == null
                                                || !scope.tools.contains(
                                                        tool.function().name())))) {
                    throw new IllegalArgumentException("Foreground exchange is outside its explicit authority");
                }
                // Construction is not operation admission and can block. Do not retain the home
                // state gate here or during provider IO. Explicit turn receipts retain construction
                // and execution debt, so another admitted auxiliary exchange can run concurrently.
                final var exchange = openExchange();
                scope.exchanges.put(exchange, false);
                scope.changedAt = clock.instant();
                try {
                    if (auxiliaryResources != null) {
                        auxiliaryResources.own(new TurnToolResources.Resource() {
                            @Override
                            public boolean terminated() {
                                return exchange.terminated();
                            }

                            @Override
                            public void close() {
                                // The exchange finally block owns closure. Retain its independent
                                // physical receipt here; never infer drainage from a returned answer.
                            }
                        });
                    }
                    // Linearizes this exchange against cooperating configuration writers, after
                    // construction. The private stream is one admitted in-flight operation.
                    scope.gate.admitted(() -> {
                        knowledge.checkActive();
                        scope.admitOperation();
                        return null;
                    });
                    if (cancelled.getAsBoolean()) {
                        throw new InterruptedException("Foreground exchange cancelled before dispatch");
                    }
                    return operation.call(exchange.client());
                } finally {
                    // Keep failed drains as debt, including close throwing or returning before termination.
                    exchange.close();
                    if (exchange.terminated()) {
                        scope.exchanges.remove(exchange);
                    }
                    scope.changedAt = clock.instant();
                }
            }
        }

        @Override
        public ChatResult chat(
                final ChatCompletionRequest request, final Consumer<PauseEvent> pauses, final BooleanSupplier cancelled)
                throws IOException, InterruptedException {
            final var exact = exactRequest(request);
            final var fenced = cancellation(cancelled);
            return exchange(exact, fenced, client -> client.chat(exact, pauses, fenced));
        }
    }

    @FunctionalInterface
    private interface ExchangeCall<T> {
        T call(ChatClient client) throws IOException, InterruptedException;
    }
}
