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

import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.ai.acp.protocol.PermissionOptionKind;
import io.yupiik.ai.acp.protocol.PromptResult;
import io.yupiik.ai.acp.protocol.StopReason;
import io.yupiik.ia.agent.core.acp.AcpContextBridge.Plan;
import io.yupiik.ia.agent.core.acp.AcpContextBridge.State;
import io.yupiik.ia.agent.core.acp.AcpContextBridge.Terminal;
import io.yupiik.ia.agent.core.agent.AgentEvent;
import io.yupiik.ia.agent.core.agent.ToolCallExecution;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.notifications.NotificationService;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.tools.FileMutation;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** A conversation's ACP route. Only an explicit turn acquires a remote session. */
public final class AcpDelegate implements AutoCloseable {
    private static final Pattern WHITESPACE = Pattern.compile("\\s");
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]");
    private static final String CONTINUE = "Continue";
    private static final String CANCEL = "Cancel";
    private static final String REVIEW = "Review";
    private static final long INTERACTION_MINUTES = 5;

    private final String clientId;
    private final String profile;
    private final AcpProcessRegistry registry;
    private final AcpContextBridge context;
    private final SessionRuntime runtime;
    private final AcpUsage usage;
    private final SessionStore store;
    private final Lock lock = new ReentrantLock();
    private final AtomicReference<String> instructions = new AtomicReference<>();
    private final AtomicReference<Preview> preview = new AtomicReference<>();
    private volatile AcpClient.Binding binding;
    private volatile boolean closed;
    private volatile Turn active;

    public AcpDelegate(
            final AcpClientConfiguration config,
            final AcpProcessRegistry registry,
            final SessionStore store,
            final SessionRuntime runtime) {
        clientId = config.id();
        profile = profile(config);
        this.registry = registry;
        this.context = new AcpContextBridge(store);
        this.store = store;
        this.runtime = runtime;
        this.usage = new AcpUsage(runtime, () -> !isClosed() && runtime.acpDelegate() == this, this::quota);
    }

    public List<AcpProcessRegistry.McpTarget> mcpTargets() {
        return isClosed() ? List.of() : registry.mcpTargets(clientId);
    }

    public Set<String> commands() {
        final var current = binding;
        return isClosed() || current == null ? Set.of() : current.commands();
    }

    public AcpControls controls() {
        final var current = binding;
        if (isClosed()) {
            return AcpControls.empty();
        }
        if (current != null && current.isActive()) {
            final var controls = current.controls();
            return current == binding && current.isActive() && !isClosed() ? controls : AcpControls.empty();
        }
        final var snapshot = preview.get();
        return snapshot == null || isClosed() ? AcpControls.empty() : snapshot.controls();
    }

    /** Called on route selection; starts no session and does not wait for the peer. */
    public void startOptionsPreview() {
        final var current = binding;
        if (isClosed() || active != null || current != null && current.isActive()) {
            return;
        }
        final var workdir = runtime.workdir();
        final var request = new Preview(null, AcpControls.empty());
        preview.set(request);
        Thread.ofVirtual().name("acp-options-preview").start(() -> {
            try {
                final var cwd = AcpClient.realDirectory(workdir);
                final var controls =
                        registry.previewOptions(clientId, cwd, () -> preview.get() == request && !isClosed());
                if (controls.isPreview()
                        && !isClosed()
                        && cwd.equals(AcpClient.realDirectory(runtime.workdir()))
                        && preview.compareAndSet(request, new Preview(cwd, controls))) {
                    runtime.acpControlsChanged(this);
                }
            } catch (final RuntimeException ignored) {
                // Preview is advisory. Explicit setup still reports its own failures normally.
            } finally {
                preview.compareAndSet(request, null);
            }
        });
    }

    /** Invalidate pending discovery and discard unsubmitted choices when leaving this route. */
    public void clearOptionsPreview() {
        preview.set(null);
    }

    private record Preview(Path cwd, AcpControls controls) {}

    /** Called with the selected route reserved by the runtime. Never acquires or restores a binding. */
    public void setOption(final String id, final String value) {
        if (runtime.acpDelegate() != this) {
            throw new IllegalStateException("The ACP provider is not selected or has changed.");
        }
        final var current = binding;
        if (isClosed()) {
            throw new IllegalStateException("The ACP session is no longer active.");
        }
        if (current == null || !current.isActive()) {
            final var snapshot = preview.get();
            if (snapshot != null
                    && snapshot.controls().isPreview()
                    && snapshot.cwd().equals(AcpClient.realDirectory(runtime.workdir()))
                    && preview.compareAndSet(
                            snapshot,
                            new Preview(snapshot.cwd(), snapshot.controls().stage(id, value)))) {
                runtime.acpControlsChanged(this);
                return;
            }
            throw new IllegalStateException("No active ACP session. Send a prompt first.");
        }
        current.setOption(id, value);
        if (isClosed() || current != binding || !current.isActive()) {
            throw new IllegalStateException("The ACP session is no longer active.");
        }
    }

    /** Stages trusted, explicitly reviewed instructions for one ordinary prompt, or clears the draft. */
    public void instructions(final String text) {
        if (text != null && text.getBytes(UTF_8).length > 64 * 1024) {
            throw new IllegalArgumentException("ACP instructions exceed 64 KiB");
        }
        if (!closed) {
            instructions.set(text == null || text.isBlank() ? null : text);
        }
    }

    public String usageSummary() {
        return usage.summary();
    }

    public String providerId() {
        return clientId;
    }

    /** Display telemetry from this peer only. A zero window and null totals mean not reported. */
    public UsageSnapshot usageSnapshot() {
        return usage.snapshot();
    }

    /** Cached account quota in the existing display format; null before a successful report. */
    public AgentEvent.UsageUpdated.Quota quota() {
        final var account = accountQuota();
        return account == null ? null : account.display(value -> feedbackLabel(value, 160, runtime.sessionId()));
    }

    /** Full cached ACP snapshot, including amounts and calendar windows; null when unknown. No I/O. */
    public AcpQuota accountQuota() {
        final var current = binding;
        final var snapshot = current == null ? null : current.accountQuota();
        return current == binding && !isClosed() ? snapshot : null;
    }

    public record UsageSnapshot(Usage totals, int contextTokens, long contextWindow, double contextPercent) {}

    public void refreshUsage() {
        usage.refresh();
    }

    public boolean run(final TurnRunner.TurnRequest request, final BooleanSupplier cancelled) {
        final var turn = new Turn(request, cancelled);
        lock.lock();
        try {
            if (closed || active != null) {
                turn.close();
                return false;
            }
            active = turn;
        } finally {
            lock.unlock();
        }
        var terminal = Terminal.TRANSPORT_FAILURE;
        try (turn) {
            final var snapshot = preview.getAndSet(null);
            if (snapshot != null && snapshot.controls().isPreview()) {
                runtime.acpControlsChanged(this);
            }
            turn.notify(service -> service.onSessionInteraction(turn.sessionId));
            terminal = runTurn(turn, snapshot);
            return terminal == Terminal.SUCCESS;
        } finally {
            final var status = terminal;
            turn.notify(service -> service.onTurnEnd(
                    turn.sessionId,
                    clientId,
                    "",
                    clientId,
                    status == Terminal.SUCCESS,
                    clientId + " [ACP]: " + statusLabel(status),
                    this::isClosed));
            lock.lock();
            try {
                active = null;
            } finally {
                lock.unlock();
            }
        }
    }

    private Terminal runTurn(final Turn turn, final Preview snapshot) {
        AcpContextBridge.Pending pending = null;
        var terminal = Terminal.TRANSPORT_FAILURE;
        String errorMessage = null;
        StopReason stopReason = null;
        try {
            final var original = turn.request.prompt();
            if (original == null) {
                throw AcpClient.failure("Local resume is not available for ACP; send a new prompt instead.");
            }
            final var slash = original.startsWith("//");
            final var draft = slash ? null : instructions.getAndSet(null);
            turn.checkCancelled();
            turn.cwd = AcpClient.realDirectory(runtime.workdir());
            final var initialSettings = snapshot != null && turn.cwd.equals(snapshot.cwd())
                    ? snapshot.controls().initialSettings()
                    : List.<Map<String, Object>>of();
            var plan = context.prepare(turn.sessionId, clientId, turn.cwd, profile);
            if (plan.state() == State.READY && !canReuse(plan)) {
                try {
                    install(
                            registry.restore(
                                    turn.sessionId, clientId, turn.cwd, plan.remoteSessionId(), initialSettings),
                            turn.sessionId);
                } catch (final AcpClient.RestoreUnsupported | AcpClient.RemoteSessionMissing unavailable) {
                    plan = plan.fresh();
                }
            }
            if (slash && (plan.projection().hasHistory() || plan.state() == State.RECOVERY_REQUIRED)) {
                throw AcpClient.failure(
                        "Send an ordinary prompt to catch up with the ACP agent before using a remote" + " command.");
            }
            review(turn, plan);
            turn.checkCancelled();
            if (plan.state() != State.READY) {
                discard(turn.sessionId);
                install(registry.acquire(turn.sessionId, clientId, turn.cwd, initialSettings), turn.sessionId);
            }
            final var remote = binding;
            turn.checkCancelled();
            if (remote == null || !remote.isActive()) {
                throw AcpClient.failure("ACP binding is no longer available");
            }
            final String payload;
            if (slash) {
                final var name = WHITESPACE.split(original.substring(2), 2)[0];
                if (!commands().contains(name)) {
                    throw AcpClient.failure("The ACP agent has not advertised that command.");
                }
                payload = original.substring(1);
            } else {
                final var input = draft == null ? original : "Instructions only:\n" + draft + "\n\n" + original;
                payload = plan.projection().prompt(input);
            }
            pending = context.begin(
                    plan,
                    remote.remoteSessionId(),
                    Objects.requireNonNullElseGet(
                            turn.request.turnId(), () -> UUID.randomUUID().toString()),
                    original);
            turn.emit(new AgentEvent.UserIntegrated(
                    runtime.redactForDisplay(original, turn.sessionId),
                    store.now(),
                    new Message.Identity(clientId, null, null),
                    turn.sessionId,
                    null,
                    null,
                    turn.cwd));
            stopReason = turn.await(remote, payload).stopReason();
            terminal = terminal(stopReason);
        } catch (final CancellationException stopped) {
            terminal = Terminal.CANCELLED;
        } catch (final AcpClient.CancellationUnsettled stopped) {
            terminal = Terminal.CANCELLED;
            turn.notice(AgentEvent.Notice.Level.WARN, stopped.getMessage());
        } catch (final AcpClient.RpcFailure failure) {
            if (failure.code() == -32800) {
                terminal = Terminal.CANCELLED;
            } else {
                errorMessage = rpcMessage(failure, turn.sessionId);
            }
        } catch (final RuntimeException failure) {
            if (!Thread.currentThread().isInterrupted()) {
                errorMessage = failure instanceof AcpClient.Failure ? failure.getMessage() : "ACP turn failed locally.";
            }
        }
        // An interrupt requests cancellation, not abandonment of the local turn cleanup.
        final var interrupted = Thread.interrupted();
        try {
            return finishTurn(turn, pending, interrupted ? Terminal.CANCELLED : terminal, stopReason, errorMessage);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Terminal finishTurn(
            final Turn turn,
            final AcpContextBridge.Pending pending,
            final Terminal outcome,
            final StopReason stopReason,
            final String errorMessage) {
        var terminal = outcome;
        var terminalError = errorMessage;
        turn.stopQuestions();
        if (pending != null) {
            try {
                final var reply = turn.reply.toString();
                // The cancellation watcher can still interrupt the turn worker during this commit.
                // Wait for the non-retryable file transaction on a thread the watcher cannot interrupt.
                CompletableFuture.runAsync(() -> context.finish(pending, outcome, reply), Thread::startVirtualThread)
                        .join();
            } catch (final RuntimeException failedCommit) {
                terminal = Terminal.TRANSPORT_FAILURE;
                terminalError = "Could not commit the ACP turn locally; its binding must be recovered.";
            }
            if (terminal != Terminal.SUCCESS) {
                discard(turn.sessionId);
            }
        }
        turn.finishTools(outcome == Terminal.CANCELLED);
        switch (terminal) {
            case SUCCESS -> turn.emit(new AgentEvent.TurnDone(turn.visibleReply.toString(), turn.sessionId, turn.cwd));
            case CANCELLED -> turn.emit(new AgentEvent.TurnCancelled(turn.sessionId, turn.cwd));
            case LIMIT -> turn.notice(AgentEvent.Notice.Level.WARN, stopLabel(stopReason.name()));
            case REFUSAL -> turn.notice(AgentEvent.Notice.Level.WARN, "The ACP agent refused the request.");
            case TRANSPORT_FAILURE ->
                turn.emit(new AgentEvent.Error(
                        Objects.requireNonNullElse(terminalError, "ACP turn failed locally."),
                        turn.sessionId,
                        turn.cwd));
        }
        return terminal;
    }

    private static Terminal terminal(final StopReason stopReason) {
        return switch (stopReason) {
            case end_turn -> Terminal.SUCCESS;
            case cancelled -> Terminal.CANCELLED;
            case max_tokens, max_turn_requests -> Terminal.LIMIT;
            case refusal -> Terminal.REFUSAL;
        };
    }

    private static String stopLabel(final String reason) {
        return switch (reason) {
            case "end_turn" -> "Completed";
            case "max_tokens" -> "The ACP agent reached its token limit.";
            case "max_turn_requests" -> "The ACP agent reached its per-turn model request limit.";
            case "cancelled" -> "Cancelled";
            case "refusal" -> "The ACP agent refused the request.";
            case "error" -> "Failed";
            default -> "Idle";
        };
    }

    private String rpcMessage(final AcpClient.RpcFailure failure, final String sessionId) {
        return switch (failure.code()) {
            case -32003 -> {
                final var message = feedbackLabel(failure.quotaMessage(), 400, sessionId);
                final var detail = failure.quotaExceeded();
                final var reset = detail == null ? null : detail.resetsAt();
                yield (message.isBlank() ? failure.getMessage() : message)
                        + (reset == null ? "" : " (Resets at " + reset + ")");
            }
            case -32002 -> "The ACP peer could not find a required resource (JSON-RPC -32002).";
            case -32601 -> "The ACP peer does not support the requested method (JSON-RPC -32601).";
            case -32602 -> "The ACP peer rejected the request parameters (JSON-RPC -32602).";
            case -32603 -> "The ACP peer reported an internal error (JSON-RPC -32603).";
            default -> failure.getMessage(); // Already synthesized by the client; never the peer's message/data.
        };
    }

    private static String statusLabel(final Terminal status) {
        return switch (status) {
            case SUCCESS -> "Completed";
            case CANCELLED -> "Cancelled";
            case LIMIT -> "Limit reached";
            case REFUSAL -> "Refused";
            case TRANSPORT_FAILURE -> "Failed";
        };
    }

    private void review(final Turn turn, final Plan plan) {
        final var projection = plan.projection();
        if (!projection.hasHistory() && plan.state() != State.RECOVERY_REQUIRED) {
            return;
        }
        final var recovery = plan.state() == State.RECOVERY_REQUIRED
                ? "The prior ACP session cannot be reused safely. Start a fresh session?\n"
                : "";
        final var title = clientId + " [ACP] - " + recovery + "Share "
                + projection.pairs().size() + " prior turn(s)? " + projection.omittedPairs() + " omitted.";
        var choice = turn.choose(title, List.of(REVIEW, CONTINUE, CANCEL));
        if (REVIEW.equals(choice)) {
            final var preview = projection.pairs().isEmpty()
                    ? "No prior text will be sent."
                    : runtime.redactForDisplay(plain(projection.prompt("")), turn.sessionId);
            choice = turn.choose(title + "\n\n" + preview, List.of(CONTINUE, CANCEL));
        }
        if (!CONTINUE.equals(choice)) {
            throw new CancellationException();
        }
    }

    private boolean canReuse(final Plan plan) {
        final var current = binding;
        if (current != null && current.isActive()) {
            if (current.remoteSessionId().equals(plan.remoteSessionId())) {
                return true;
            }
            current.close();
            runtime.acpControlsChanged(this);
        }
        return false;
    }

    private void install(final AcpClient.Binding next, final String sessionId) {
        lock.lock();
        try {
            if (closed) {
                next.close();
                throw new CancellationException();
            }
            if (binding == next) {
                return;
            }
            binding = next;
        } finally {
            lock.unlock();
        }
        next.onControls(() -> {
            if (!isClosed() && binding == next) {
                runtime.acpControlsChanged(this);
            }
        });
        next.onQuotaChanged(() -> {
            if (binding == next) {
                usage.refresh();
            }
        });
        next.onSessionFeedback(update -> {
            if (!isClosed() && binding == next && runtime.acpDelegate() == this) {
                final var feedback = remoteFeedback(update.payload(), sessionId);
                if (feedback != null) {
                    try {
                        runtime.publish(new AgentEvent.Notice(
                                feedback.level(), feedback.message(), sessionId, runtime.workdir()));
                    } catch (final RuntimeException ignored) {
                        // Rendering cannot alter the binding or a subsequent turn.
                    }
                }
            }
        });
        runtime.acpControlsChanged(this);
    }

    private record Feedback(AgentEvent.Notice.Level level, String message) {}

    private Feedback remoteFeedback(final Map<String, Object> update, final String sessionId) {
        final var title = feedbackLabel(text(update.get("title")), 160, sessionId);
        if (title.isBlank()) {
            return null;
        }
        final var prefix = clientId + " [ACP] - ";
        if ("session_info_update".equals(update.get("sessionUpdate"))) {
            // A peer title is a hint, not a local rename. Ignore other remote metadata.
            return new Feedback(AgentEvent.Notice.Level.INFO, prefix + "Remote title: " + title);
        }
        if (!(update.get("severity") instanceof String severity) || severity.isBlank()) {
            return null;
        }
        final var description = feedbackLabel(text(update.get("description")), 400, sessionId);
        final var level =
                switch (severity) {
                    case "warning" -> AgentEvent.Notice.Level.WARN;
                    case "error" -> AgentEvent.Notice.Level.ERROR;
                    default -> AgentEvent.Notice.Level.INFO;
                };
        return new Feedback(level, prefix + title + (description.isEmpty() ? "" : ": " + description));
    }

    private String feedbackLabel(final String value, final int limit, final String sessionId) {
        final var line = feedbackText(runtime.redactForDisplay(plain(value), sessionId))
                .replace('\n', ' ')
                .replace('\t', ' ')
                .strip();
        return line.length() > limit ? line.substring(0, limit) + "..." : line;
    }

    private static String feedbackText(final String redacted) {
        // These fields are plain text, even when passed to a frontend with Markdown rendering.
        return redacted.replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("[", "&#91;")
                .replace("]", "&#93;")
                .replace("`", "&#96;");
    }

    private void discard(final String sessionId) {
        final var previous = binding;
        final var hadQuota = previous != null && previous.accountQuota() != null;
        binding = null;
        registry.release(sessionId, clientId);
        if (hadQuota) {
            usage.refresh();
        }
        if (previous != null) {
            runtime.acpControlsChanged(this);
        }
    }

    private boolean isClosed() {
        return closed || runtime.isClosed();
    }

    @Override
    public void close() {
        final Turn turn;
        final AcpClient.Binding remote;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            turn = active;
            remote = binding;
            binding = null;
            instructions.set(null);
            clearOptionsPreview();
        } finally {
            lock.unlock();
        }
        if (turn != null) {
            turn.stopQuestions();
            registry.release(turn.sessionId, clientId);
        } else if (remote != null) {
            remote.close();
        }
        if (remote != null) {
            runtime.acpControlsChanged(this);
        }
    }

    private static String profile(final AcpClientConfiguration config) {
        // Hash only the trusted launch declaration, never inherited values or the actual environment.
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            for (final var arg : config.argv()) {
                digest.update(arg.getBytes(UTF_8));
                digest.update((byte) 0);
            }
            digest.update((byte) 0xff);
            for (final var name :
                    config.environment().inherit().stream().sorted().toList()) {
                digest.update(name.getBytes(UTF_8));
                digest.update((byte) 0);
            }
            config.environment().set().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> {
                        digest.update((byte) 0xff);
                        digest.update(entry.getKey().getBytes(UTF_8));
                        digest.update((byte) 0);
                        digest.update(entry.getValue().getBytes(UTF_8));
                        digest.update((byte) 0);
                    });
            return "v1:" + HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String plain(final String text) {
        return CONTROLS.matcher(text.replace("\r\n", "\n")).replaceAll("");
    }

    private static String text(final Object value) {
        return value instanceof String s ? s : "";
    }

    private static boolean userVisible(final Map<?, ?> block) {
        return !(block.get("annotations") instanceof Map<?, ?> annotations
                && annotations.get("audience") instanceof List<?> audience
                && !audience.contains("user"));
    }

    private static String contentPlaceholder(final String type) {
        return switch (type) {
            case "image" -> "Image not displayed";
            case "audio" -> "Audio not played";
            case "resource" -> "Embedded resource not opened";
            case "resource_link" -> "Resource link not opened";
            default -> "";
        };
    }

    private final class Turn implements AcpClient.Listener, AutoCloseable {
        private final TurnRunner.TurnRequest request;
        private final String sessionId;
        private final BooleanSupplier cancelled;
        private final Lock turnLock = new ReentrantLock();
        private final StringBuilder reply = new StringBuilder();
        private final StringBuilder visibleReply = new StringBuilder();
        private final Map<String, Tool> tools = new LinkedHashMap<>();
        private final Map<String, String> compactions = new HashMap<>();
        private final Map<String, Child> children = new HashMap<>();
        private final Set<String> omittedContent = new HashSet<>();
        private String lastPlan;
        private boolean receivedTokenUsage;
        private boolean codex;
        private final ExecutorService questions = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("acp-permissions").factory());
        private volatile boolean stopping;
        private Path cwd = runtime.workdir().toAbsolutePath().normalize();

        private Turn(final TurnRunner.TurnRequest request, final BooleanSupplier cancelled) {
            this.request = request;
            this.sessionId = Objects.requireNonNull(request.sessionId());
            this.cancelled = cancelled;
        }

        private boolean stopped() {
            return stopping
                    || isClosed()
                    || cancelled.getAsBoolean()
                    || Thread.currentThread().isInterrupted();
        }

        private void checkCancelled() {
            if (stopped()) {
                throw new CancellationException();
            }
        }

        private PromptResult await(final AcpClient.Binding remote, final String payload) {
            codex = remote.codex();
            final var result = remote.prompt(payload, this).toCompletableFuture();
            var interrupted = false;
            var cancelSent = false;
            try {
                while (true) {
                    if (!cancelSent && stopped()) {
                        remote.cancel();
                        stopQuestions();
                        cancelSent = true;
                    }
                    try {
                        final var response = result.get(50, TimeUnit.MILLISECONDS);
                        if (cancelSent || stopped()) {
                            throw new CancellationException();
                        }
                        return response;
                    } catch (final TimeoutException wait) {
                        // Poll the cancellation probe, not a generation timeout.
                    } catch (final InterruptedException stop) {
                        interrupted = true;
                        if (!cancelSent) {
                            remote.cancel();
                            stopQuestions();
                            cancelSent = true;
                        }
                    } catch (final ExecutionException failure) {
                        throw AcpClient.propagate(failure.getCause());
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private String choose(final String title, final List<String> options) {
            checkCancelled();
            final var choice = request.env().io().pickForAcp(title, options).toCompletableFuture();
            final var deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(INTERACTION_MINUTES);
            try {
                while (System.nanoTime() < deadline) {
                    checkCancelled();
                    try {
                        return choice.get(50, TimeUnit.MILLISECONDS)
                                .filter(options::contains)
                                .orElse(CANCEL);
                    } catch (final TimeoutException wait) {
                        // A disconnected or dismissed frontend must never grant permission.
                    }
                }
                return CANCEL;
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return CANCEL;
            } catch (final ExecutionException unavailable) {
                return CANCEL;
            } finally {
                choice.cancel(false);
            }
        }

        @Override
        public CompletionStage<String> onPermission(final AcpClient.Permission permission) {
            final var result = new CompletableFuture<String>();
            try {
                questions.execute(() -> {
                    String decision = null;
                    try {
                        if (!stopped()) {
                            decision = permission(permission);
                        }
                    } catch (final RuntimeException cancelledOrUnavailable) {
                        // Fail closed on all frontend failures.
                    } finally {
                        result.complete(decision);
                    }
                });
            } catch (final RejectedExecutionException stopped) {
                result.complete(null);
            }
            return result;
        }

        private String permission(final AcpClient.Permission permission) {
            final var labels = new ArrayList<String>();
            final var choices = new HashMap<String, Option>();
            if (!(permission.payload().get("options") instanceof List<?> options)) {
                return null;
            }
            for (final var item : options) {
                if (!(item instanceof Map<?, ?> option)
                        || !permission.optionIds().contains(text(option.get("optionId")))) {
                    return null;
                }
                final PermissionOptionKind kind;
                try {
                    kind = PermissionOptionKind.valueOf(text(option.get("kind")));
                } catch (final IllegalArgumentException unsupported) {
                    continue;
                }
                final var label = (labels.size() + 1) + ". " + label(text(option.get("name")), 160) + " (" + kind + ")";
                labels.add(label);
                choices.put(label, new Option(text(option.get("optionId")), kind));
            }
            if (labels.isEmpty()) {
                return null;
            }
            labels.add(CANCEL);
            final var tool = permission.payload().get("toolCall") instanceof Map<?, ?> call
                    ? label(text(call.get("title")), 160)
                    : "";
            notify(service -> service.onApprovalRequired(
                    sessionId, clientId, "ACP", "main", ApprovalGate.Origin.PERMISSION, this::stopped));
            try {
                final var selected = choices.get(choose(clientId + " [ACP] permission - " + tool, labels));
                if (selected == null || stopped()) {
                    return null;
                }
                if (selected.kind() == PermissionOptionKind.allow_always
                        && !"Grant persistently"
                                .equals(choose(
                                        clientId + " [ACP] - Explicitly confirm persistent permission for " + tool,
                                        List.of("Grant persistently", CANCEL)))) {
                    return null;
                }
                return stopped() ? null : selected.id();
            } finally {
                notify(service -> service.onSessionInteraction(sessionId));
            }
        }

        @Override
        public void onUpdate(final AcpClient.Update update) {
            turnLock.lock();
            try {
                if (isClosed()) {
                    return;
                }
                final var data = update.payload();
                final var type = text(data.get("sessionUpdate"));
                if (!update.historical() && "token_usage".equals(type)) {
                    // A cancelled or failed prompt can still have completed chargeable model calls.
                    receivedTokenUsage |= usage.call(data);
                    return;
                }
                if (stopping) {
                    return;
                }
                if (!update.historical()) {
                    switch (type) {
                        case "agent_message_chunk" -> message(data.get("content"));
                        case "tool_call", "tool_call_update" -> tool(data);
                        case "plan" -> plan(data.get("entries"));
                        case "usage_update" -> usage.update(data);
                        case "notice", "session_info_update" -> {
                            final var feedback = remoteFeedback(data, sessionId);
                            if (feedback != null) {
                                notice(feedback.level(), feedback.message());
                            }
                        }
                        case "compaction_update" -> compaction(data);
                        case "subagent_update" -> subagent(data);
                        default -> {
                            // Do not surface prompt echoes, thoughts, child messages or retained summaries.
                        }
                    }
                }
            } finally {
                turnLock.unlock();
            }
        }

        @Override
        public void onPromptResult(final Map<String, Object> result) {
            if (!isClosed()) {
                usage.result(result, receivedTokenUsage, codex);
            }
        }

        private void message(final Object content) {
            if (!(content instanceof Map<?, ?> block) || !userVisible(block)) {
                return;
            }
            final var type = text(block.get("type"));
            if ("text".equals(type)) {
                final var chunk = plain(text(block.get("text")));
                if (!chunk.isEmpty()) {
                    reply.append(chunk);
                    final var visible = display(chunk);
                    visibleReply.append(visible);
                    emit(new AgentEvent.TextDelta(visible, sessionId, cwd));
                }
            } else {
                final var placeholder = contentPlaceholder(type);
                if (!placeholder.isEmpty() && omittedContent.add(type)) {
                    feedback(AgentEvent.Notice.Level.INFO, placeholder + '.');
                }
            }
        }

        private void plan(final Object value) {
            if (!(value instanceof List<?> entries)) {
                return;
            }
            var total = 0;
            var completed = 0;
            var next = "";
            var current = "";
            for (final var entry : entries) {
                if (!(entry instanceof Map<?, ?> row) || !(row.get("content") instanceof String content)) {
                    continue;
                }
                switch (text(row.get("status"))) {
                    case "pending" -> {
                        if (next.isEmpty()) {
                            next = feedbackLabel(content, 160);
                        }
                    }
                    case "in_progress" -> {
                        if (current.isEmpty()) {
                            current = feedbackLabel(content, 160);
                        }
                    }
                    case "completed" -> ++completed;
                    default -> {
                        continue;
                    }
                }
                ++total;
            }
            if (total == 0 && !entries.isEmpty()) {
                return;
            }
            final var summary = total == 0
                    ? "Plan cleared"
                    : "Plan: " + completed + '/' + total + " complete"
                            + (!current.isEmpty() ? " - " + current : next.isEmpty() ? "" : " - Next: " + next);
            if (!summary.equals(lastPlan)) {
                lastPlan = summary;
                status(summary);
            }
        }

        private void compaction(final Map<String, Object> update) {
            final var id = text(update.get("compactionId"));
            final var state = text(update.get("status"));
            if (id.isBlank() || state.isBlank() || state.equals(compactions.put(id, state))) {
                return;
            }
            // A remote compaction is not a local context rewrite. Do not copy summary/error payloads.
            switch (state) {
                case "in_progress" -> status("Compacting remote context");
                case "completed" -> feedback(AgentEvent.Notice.Level.INFO, "Remote context compacted.");
                case "failed" -> feedback(AgentEvent.Notice.Level.WARN, "Remote context compaction failed.");
                case "cancelled" -> feedback(AgentEvent.Notice.Level.INFO, "Remote context compaction cancelled.");
                default -> status("Remote context compaction status unavailable");
            }
        }

        private void subagent(final Map<String, Object> update) {
            final var id = text(update.get("sessionId"));
            if (id.isBlank()) {
                return;
            }
            final var child = children.computeIfAbsent(id, ignored -> new Child());
            if (update.containsKey("title")) {
                child.title = feedbackLabel(text(update.get("title")), 100);
            }
            if (update.containsKey("state")) {
                child.state = update.get("state") instanceof Map<?, ?> state
                        ? switch (text(state.get("state"))) {
                            case "running" -> "Running";
                            case "requires_action" -> "Waiting for user action";
                            case "idle" -> stopLabel(text(state.get("stopReason")));
                            default -> "State unavailable";
                        }
                        : "State unavailable";
            }
            final var summary = "Subagent" + (child.title.isEmpty() ? "" : " " + child.title) + ": " + child.state;
            if (!summary.equals(child.lastSummary)) {
                child.lastSummary = summary;
                status(summary);
            }
        }

        private void status(final String message) {
            emit(new AgentEvent.Status(clientId + " [ACP] - " + message, sessionId, cwd));
        }

        private void feedback(final AgentEvent.Notice.Level level, final String message) {
            notice(level, clientId + " [ACP] - " + message);
        }

        private void tool(final Map<String, Object> update) {
            final var remoteId = text(update.get("toolCallId"));
            if (remoteId.isBlank()) {
                return;
            }
            final var tool = tools.computeIfAbsent(remoteId, ignored -> new Tool());
            if (tool.finished) {
                return;
            }
            if (update.get("title") instanceof String title) {
                final var safeTitle = feedbackLabel(title, 160);
                if (!safeTitle.isBlank()) {
                    tool.title = safeTitle;
                }
            }
            if (!tool.started) {
                tool.started = true;
                tool.eventName = tool.title;
                emit(new AgentEvent.ToolStarted(tool.eventName, "{}", tool.ordinal, sessionId, null, null, cwd));
            }
            if (update.get("content") instanceof List<?> content) {
                // A present array replaces the whole snapshot; omitted fields leave it intact.
                tool.diffs.clear();
                final var output = new StringBuilder();
                for (final var item : content) {
                    if (item instanceof Map<?, ?> block) {
                        final var entry =
                                switch (text(block.get("type"))) {
                                    case "diff" -> {
                                        final var diff = diff(block);
                                        if (diff != null) {
                                            tool.diffs.put(diff.path(), diff);
                                        }
                                        yield "";
                                    }
                                    case "content" -> toolContent(block.get("content"));
                                    case "terminal" -> "(Remote terminal output not attached)";
                                    case "session" -> "(Remote subagent session)";
                                    default -> "";
                                };
                        if (!entry.isEmpty()) {
                            if (!output.isEmpty()) {
                                output.append('\n');
                            }
                            output.append(entry);
                        }
                    }
                }
                tool.output = feedbackText(output.toString());
            }
            switch (text(update.get("status"))) {
                case "completed" -> finishTool(tool, true);
                case "failed" -> finishTool(tool, false);
                case "pending" -> toolStatus(tool, "Pending");
                case "in_progress" -> toolStatus(tool, "Running");
                default -> {
                    /* No known status transition. */
                }
            }
        }

        private void toolStatus(final Tool tool, final String state) {
            final var summary = tool.title + ": " + state;
            if (!summary.equals(tool.lastStatus)) {
                tool.lastStatus = summary;
                status(summary);
            }
        }

        private String toolContent(final Object value) {
            if (!(value instanceof Map<?, ?> block) || !userVisible(block)) {
                return "";
            }
            final var type = text(block.get("type"));
            if ("text".equals(type)) {
                return text(block.get("text"));
            }
            final var placeholder = contentPlaceholder(type);
            return placeholder.isEmpty() ? "" : '(' + placeholder + ')';
        }

        private FileMutation diff(final Map<?, ?> block) {
            final var file = text(block.get("path"));
            if (file.isBlank() || !redact(file).equals(file) || file.contains("\n") || file.contains("\t")) {
                return null;
            }
            try {
                final var path = Path.of(file).normalize();
                if (!path.isAbsolute()
                        || !path.startsWith(cwd)
                        || path.equals(cwd)
                        || !(block.get("newText") instanceof String after)) {
                    return null;
                }
                final var before = block.get("oldText") instanceof String old ? redact(old) : null;
                final var kind = before == null ? FileMutation.Kind.CREATE : FileMutation.Kind.UPDATE;
                return new FileMutation(path, kind, new FileMutation.Content(before, redact(after)));
            } catch (final InvalidPathException invalid) {
                return null;
            }
        }

        private void finishTool(final Tool tool, final boolean success) {
            tool.finished = true;
            if (!tool.diffs.isEmpty()) {
                emit(new AgentEvent.ToolFilesChanged(
                        tool.eventName,
                        new ArrayList<>(tool.diffs.values()),
                        tool.ordinal,
                        sessionId,
                        null,
                        null,
                        cwd));
            }
            emit(new AgentEvent.ToolFinished(
                    tool.eventName, tool.output, success, false, tool.ordinal, sessionId, null, null, cwd));
        }

        private void finishTools(final boolean cancelled) {
            tools.values().forEach(tool -> {
                if (!tool.finished) {
                    final var diagnostic = cancelled
                            ? "Turn cancelled before this tool reported a final status."
                            : "The ACP tool did not report a final status.";
                    tool.output = diagnostic + (tool.output.isEmpty() ? "" : "\n" + tool.output);
                    finishTool(tool, false);
                }
            });
        }

        private String label(final String value, final int limit) {
            final var line =
                    display(value).replace('\n', ' ').replace('\t', ' ').strip();
            return line.length() > limit ? line.substring(0, limit) + "..." : line;
        }

        private String display(final String text) {
            return redact(text).replace("<", "&lt;").replace(">", "&gt;");
        }

        private String feedbackLabel(final String value, final int limit) {
            return AcpDelegate.this.feedbackLabel(value, limit, sessionId);
        }

        private String feedbackText(final String value) {
            return AcpDelegate.feedbackText(redact(value));
        }

        private String redact(final String text) {
            return runtime.redactForDisplay(plain(text), sessionId);
        }

        private void notice(final AgentEvent.Notice.Level level, final String message) {
            if (!isClosed()) {
                try {
                    request.env().frontend().notice(level, message);
                } catch (final RuntimeException ignored) {
                    // The conversational state is independent of the frontend lifetime.
                }
            }
        }

        private void emit(final AgentEvent event) {
            if (!isClosed()) {
                try {
                    runtime.publish(event);
                } catch (final RuntimeException ignored) {
                    // Rendering cannot alter the remote or durable terminal state.
                }
            }
        }

        private void notify(final Consumer<NotificationService> action) {
            try {
                final var service =
                        runtime.loop() == null ? null : runtime.loop().notificationService();
                if (service != null) {
                    action.accept(service);
                }
            } catch (final RuntimeException ignored) {
                // A sink cannot grant permission or fail a turn.
            }
        }

        private void stopQuestions() {
            turnLock.lock();
            try {
                stopping = true;
                questions.shutdownNow();
            } finally {
                turnLock.unlock();
            }
        }

        @Override
        public void close() {
            stopQuestions();
        }
    }

    private static final class Tool {
        private final long ordinal = ToolCallExecution.nextToolCallOrdinal();
        private final Map<Path, FileMutation> diffs = new LinkedHashMap<>();
        private String title = "ACP tool";
        // Frontends index tools by (name, ordinal); later ACP titles are display-only.
        private String eventName;
        private String output = "";
        private String lastStatus;
        private boolean started;
        private boolean finished;
    }

    private static final class Child {
        private String title = "";
        private String state = "Discovered";
        private String lastSummary;
    }

    private record Option(String id, PermissionOptionKind kind) {}
}
