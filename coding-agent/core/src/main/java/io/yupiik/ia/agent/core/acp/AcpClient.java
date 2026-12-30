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

import io.yupiik.ai.acp.protocol.AgentCapabilities;
import io.yupiik.ai.acp.protocol.Content;
import io.yupiik.ai.acp.protocol.Info;
import io.yupiik.ai.acp.protocol.Initialize;
import io.yupiik.ai.acp.protocol.Initialized;
import io.yupiik.ai.acp.protocol.McpServer;
import io.yupiik.ai.acp.protocol.Prompt;
import io.yupiik.ai.acp.protocol.PromptResult;
import io.yupiik.ai.acp.protocol.Session;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** An ACP v1 process generation. Obtain conversation bindings through {@link AcpProcessRegistry}. */
public final class AcpClient implements AutoCloseable {
    private static final Set<String> CONTROLS =
            Set.of("available_commands_update", "current_mode_update", "config_option_update");
    private static final Pattern COMMAND = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}");
    private static final int MAX_EARLY_UPDATES = 16;
    private static final int MAX_EARLY_BYTES = 1024 * 1024;
    private static final long TOOL_DRAIN_MILLIS = 250;
    private static final int MAX_RETIRED_TOOLS = 1024;
    private static final Set<String> ENVIRONMENT = Set.of(
            "HOME",
            "USER",
            "LOGNAME",
            "LANG",
            "LANGUAGE",
            "LC_ALL",
            "LC_CTYPE",
            "LC_MESSAGES",
            "TMPDIR",
            "TMP",
            "TEMP",
            "USERPROFILE",
            "USERNAME",
            "HOMEDRIVE",
            "HOMEPATH",
            "SYSTEMROOT",
            "WINDIR",
            "SYSTEMDRIVE",
            "COMSPEC",
            "PATHEXT",
            "APPDATA",
            "LOCALAPPDATA",
            "PROGRAMDATA");
    private static final Map<String, Object> CANCELLED = Map.of("outcome", Map.of("outcome", "cancelled"));
    private final Lock lock = new ReentrantLock();
    private final ReentrantLock creation = new ReentrantLock();
    private final Process process;
    private final AcpWire wire;
    private final JsonMapper json;
    private final ScheduledExecutorService timer;
    private final AcpProcessRegistry.Deadlines deadlines;
    private final Runnable changed;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<ProcessHandle> descendants = ConcurrentHashMap.newKeySet();
    private final Map<String, Binding> bindings = new HashMap<>();
    private final Set<String> retired = new HashSet<>();
    private AgentCapabilities capabilities;
    private boolean codex;
    private boolean supportsQuota;
    private AcpQuota quota;
    private Establishing establishing;
    private volatile boolean poisoned;

    AcpClient(
            final AcpClientConfiguration configuration,
            final Path launchDirectory,
            final JsonMapper json,
            final ScheduledExecutorService timer,
            final AcpProcessRegistry.Deadlines deadlines,
            final Runnable changed) {
        final var executable = Path.of(configuration.argv().getFirst());
        if (!executable.isAbsolute() || !Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
            throw failure("ACP executable is unavailable");
        }
        final var builder = new ProcessBuilder(isolatedCommand(configuration.argv()))
                .directory(realDirectory(launchDirectory).toFile());
        final var env = builder.environment();
        final var inherited = new HashMap<>(env);
        env.clear();
        final var environment = configuration.environment();
        final var windows = System.getProperty("os.name").startsWith("Windows");
        inherited.forEach((name, value) -> {
            final var key = windows ? name.toUpperCase(Locale.ROOT) : name;
            if (!"PATH".equalsIgnoreCase(key)
                    && (ENVIRONMENT.contains(key)
                            || key.startsWith("LC_")
                            || environment.inherit().stream()
                                    .anyMatch(allowed ->
                                            windows ? name.equalsIgnoreCase(allowed) : name.equals(allowed)))) {
                env.put(name, value);
            }
        });
        final var systemRoot = env.get("SystemRoot");
        environment.set().forEach((name, value) -> {
            if (windows) {
                env.keySet().removeIf(name::equalsIgnoreCase);
            }
            env.put(name, value);
        });
        env.put(
                "PATH",
                windows
                        ? (systemRoot == null ? "C:\\Windows" : systemRoot) + "\\System32"
                        : "/usr/bin:/bin:/usr/sbin:/sbin");
        try {
            this.process = builder.start();
        } catch (final IOException | RuntimeException ignored) {
            throw failure("ACP process could not be started");
        }
        this.json = json;
        this.timer = timer;
        this.deadlines = deadlines;
        this.changed = changed;
        this.wire = new AcpWire(process, json, timer, this::inbound, this::disconnected);
        wire.start();
    }

    private static List<String> isolatedCommand(final List<String> argv) {
        if ("Linux".equals(System.getProperty("os.name"))) {
            // Use system paths, not the user's PATH. A ProcessBuilder child is not a group
            // leader, so setsid execs the peer in place and the Process still tracks it.
            for (final var candidate : List.of("/usr/bin/setsid", "/bin/setsid")) {
                final var path = Path.of(candidate);
                if (Files.isRegularFile(path) && Files.isExecutable(path)) {
                    // Keep terminal Ctrl+C in the CLI; the peer is cancelled via ACP instead.
                    final var command = new ArrayList<String>(argv.size() + 2);
                    command.add(candidate);
                    command.add("--");
                    command.addAll(argv);
                    return command;
                }
            }
        }
        return argv;
    }

    void initialize() {
        final var request = wire.request(
                "initialize",
                new Initialize(
                        1,
                        Map.of(
                                "session",
                                        Map.of(
                                                "configOptions",
                                                Map.of("boolean", Map.of()),
                                                "notices",
                                                Map.of(),
                                                "tokenUsage",
                                                Map.of(),
                                                "compaction",
                                                Map.of()),
                                "subagents", Map.of()),
                        new Info("yca", "YCA", null)));
        request.deadline(deadlines.startupMillis(), timer, wire);
        final var result = request.result().join();
        if (!Long.valueOf(1).equals(AcpWire.integer(result.get("protocolVersion")))) {
            throw failure("ACP peer does not support protocol version 1");
        }
        final var initialized = decode(Initialized.class, result);
        capabilities = initialized.agentCapabilities();
        final var agent =
                initialized.agentInfo() == null ? null : initialized.agentInfo().name();
        codex = "@agentclientprotocol/codex-acp".equals(agent) || "codex-acp".equals(agent);
        lock.lock();
        try {
            supportsQuota =
                    result.get("agentCapabilities") instanceof Map<?, ?> caps && caps.get("quota") instanceof Map<?, ?>;
            if (supportsQuota) {
                final var call = wire.request("quota/status", Map.of());
                call.deadline(deadlines.startupMillis(), timer, wire);
                // Apply the response before later notifications on the wire, without blocking session
                // setup.
                call.result().whenComplete((snapshot, error) -> {
                    lock.lock();
                    try {
                        replaceQuota(error == null ? AcpQuota.parse(snapshot) : null);
                    } finally {
                        lock.unlock();
                    }
                });
            } else {
                quota = null;
            }
        } finally {
            lock.unlock();
        }
    }

    AcpControls previewOptions(final Path cwd) {
        if (!supports("options") || !acceptsBindings()) {
            return AcpControls.empty();
        }
        // Do not take the creation lock or install an Establishing: an explicit turn can set up
        // and prompt on this wire even while this read-only request is outstanding.
        final var call = wire.request("session/options", Map.of("cwd", cwd.toString()));
        call.deadline(deadlines.startupMillis(), timer, wire);
        return AcpControls.preview(call.result().join());
    }

    Binding bind(
            final Path cwd,
            final String restoreId,
            final List<McpServer> mcpServers,
            final List<Map<String, Object>> initialSettings) {
        creation.lock();
        try {
            final var withSettings = supports("options") && !initialSettings.isEmpty();
            final var binding = bindOnce(cwd, restoreId, mcpServers, withSettings ? initialSettings : List.of());
            // Only an explicit, unambiguous Invalid params rejection allows retrying setup.
            return binding == null ? bindOnce(cwd, restoreId, mcpServers, List.of()) : binding;
        } finally {
            creation.unlock();
            changed.run();
        }
    }

    private Binding bindOnce(
            final Path cwd,
            final String restoreId,
            final List<McpServer> mcpServers,
            final List<Map<String, Object>> initialSettings) {
        final CompletableFuture<Binding> ready;
        lock.lock();
        try {
            if (!acceptsBindings()) {
                throw failure("ACP connection is unavailable for new sessions");
            }
            final var realCwd = realDirectory(cwd);
            if (!cwd.equals(realCwd)) {
                throw failure("ACP working directory changed during session setup");
            }
            final var mcpCapabilities = capabilities == null ? null : capabilities.mcpCapabilities();
            if (mcpServers.stream().anyMatch(server -> "http".equals(server.type()))
                    && (mcpCapabilities == null || !mcpCapabilities.http())) {
                throw failure("ACP peer does not advertise mcpCapabilities.http required by"
                        + " yca.acp.clients[].mcpServers");
            }
            final String method;
            final var params = new HashMap<String, Object>();
            params.put("cwd", realCwd.toString());
            params.put("mcpServers", mcpServers);
            if (!initialSettings.isEmpty()) {
                params.put("configOptions", initialSettings);
            }
            if (restoreId == null) {
                method = "session/new";
            } else {
                if (bindings.containsKey(restoreId)) {
                    throw failure("ACP restore ID is already in use on this connection");
                }
                if (retired.contains(restoreId)) {
                    // Late frames for a released binding cannot safely be routed to a new one on this wire.
                    throw new RemoteSessionMissing();
                }
                method = supports("resume")
                        ? "session/resume"
                        : capabilities != null && capabilities.loadSession() ? "session/load" : null;
                if (method == null) {
                    throw new RestoreUnsupported();
                }
                params.put("sessionId", restoreId);
            }
            final var pending = new Establishing(restoreId);
            establishing = pending;
            final var call = wire.request(method, params);
            call.deadline(deadlines.startupMillis(), timer, wire);
            // Attach while holding the routing lock: the response binds its ID before the reader can
            // route
            // another update. No application callback runs from this continuation.
            ready = call.result()
                    .handle((response, error) ->
                            establish(pending, cwd, method, !initialSettings.isEmpty(), response, error));
        } finally {
            lock.unlock();
        }
        return ready.join();
    }

    private Binding establish(
            final Establishing pending,
            final Path cwd,
            final String method,
            final boolean withSettings,
            final Map<String, Object> response,
            final Throwable error) {
        lock.lock();
        try {
            establishing = null;
            if (error != null) {
                if (withSettings && pending.earlyId != null) {
                    poisoned = true; // An update is evidence the peer may already have set up the session.
                    throw propagate(error);
                }
                if (withSettings && error instanceof RpcFailure rpc && rpc.code() == -32602) {
                    return null;
                }
                if (error instanceof DeadlineExceeded) {
                    poisoned = true; // An unacknowledged creation may still succeed remotely.
                }
                if (pending.restoreId != null && error instanceof RpcFailure rpc) {
                    if (rpc.code() == -32601) {
                        throw new RestoreUnsupported();
                    }
                    if (rpc.code() == -32002) {
                        throw new RemoteSessionMissing();
                    }
                }
                if ("session/new".equals(method) && error instanceof RpcFailure rpc && rpc.code() == -32602) {
                    throw new RpcFailure(
                            rpc.code(),
                            "ACP peer rejected the private session setup (working directory or MCP servers)");
                }
                throw propagate(error);
            }
            final var returnedId = response.containsKey("sessionId") ? response.get("sessionId") : pending.restoreId;
            if (!(returnedId instanceof String id)
                    || id.isBlank()
                    || pending.overflow
                    || (pending.restoreId != null && !id.equals(pending.restoreId))
                    || (pending.earlyId != null && !id.equals(pending.earlyId))) {
                poisoned = true;
                throw failure("ACP session response could not be routed unambiguously");
            }
            final var conflict = bindings.get(id);
            if (conflict != null || retired.contains(id)) {
                poisoned = true;
                if (conflict != null) {
                    conflict.release(failure("ACP returned a conflicting session ID"), false);
                }
                throw failure("ACP returned a conflicting session ID");
            }
            if (!wire.isOpen()) {
                throw failure("ACP connection is closed");
            }
            final var binding = new Binding(id, cwd, immutable(response), List.copyOf(pending.updates));
            bindings.put(id, binding);
            return binding;
        } finally {
            lock.unlock();
        }
    }

    private boolean supports(final String capability) {
        return capabilities != null
                && capabilities.sessionCapabilities() != null
                && (capabilities.sessionCapabilities().get(capability) instanceof Map<?, ?>
                        || Boolean.TRUE.equals(
                                capabilities.sessionCapabilities().get(capability)));
    }

    private void replaceQuota(final AcpQuota snapshot) {
        if (!Objects.equals(quota, snapshot)) {
            quota = snapshot;
            List.copyOf(bindings.values()).forEach(Binding::quotaChanged);
        }
    }

    private void inbound(final AcpWire.Envelope envelope) {
        lock.lock();
        try {
            if (envelope.id() != null && !"session/request_permission".equals(envelope.method())) {
                wire.error(envelope.id(), -32601, "Method not found");
                return;
            }
            if (envelope.id() == null && "quota/status_update".equals(envelope.method())) {
                // The initialize waiter may not yet have installed the capability. Buffer the latest
                // snapshot.
                final var snapshot = AcpQuota.parse(envelope.params());
                if (snapshot != null) {
                    replaceQuota(snapshot);
                }
                return;
            }
            if (envelope.id() == null && !"session/update".equals(envelope.method())) {
                return;
            }
            final var sessionId = envelope.params().get("sessionId");
            final var binding = sessionId instanceof String id ? bindings.get(id) : null;
            if (envelope.id() != null) {
                if (binding == null || binding.turn == null || binding.turn.stopping || binding.turn.settled) {
                    wire.reply(envelope.id(), CANCELLED);
                } else {
                    binding.permission(envelope);
                }
                return;
            }
            final var update =
                    new Update(immutable(AcpWire.object(envelope.params().get("update"))), false);
            if (binding != null) {
                binding.update(update, envelope.size());
            } else if (establishing != null && sessionId instanceof String id && !retired.contains(id)) {
                establishing.update(id, update, envelope.size());
            }
        } finally {
            lock.unlock();
        }
    }

    boolean acceptsBindings() {
        return wire.isOpen() && !poisoned;
    }

    boolean hasBindings() {
        lock.lock();
        try {
            return !bindings.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    boolean isConnected() {
        return wire.isOpen();
    }

    boolean isProcessAlive() {
        return process.isAlive();
    }

    void trackDescendants() {
        descendants.removeIf(handle -> !handle.isAlive());
        process.descendants().forEach(descendants::add);
    }

    private void disconnected() {
        lock.lock();
        try {
            List.copyOf(bindings.values()).forEach(Binding::peerDisconnected);
        } finally {
            lock.unlock();
        }
        changed.run();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        wire.fail("ACP connection closed");
        trackDescendants();
        // Request descendant exit before stopping the parent (which may be able to reap them).
        descendants.forEach(ProcessHandle::destroy);
        waitForExit(false);
        trackDescendants();
        process.toHandle().destroy();
        waitForExit(true);
        trackDescendants();
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
            process.toHandle().destroyForcibly();
        }
        waitForExit(true);
        try (var stdout = process.getInputStream();
                var stdin = process.getOutputStream();
                var stderr = process.getErrorStream()) {
            // Close all local pipe ends after stopping their owners, including on partial startup.
        } catch (final IOException ignored) {
            // Already disconnected.
        }
    }

    private void waitForExit(final boolean includeParent) {
        final var end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
        while ((includeParent && process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive))
                && System.nanoTime() < end) {
            try {
                Thread.sleep(10);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static Path realDirectory(final Path directory) {
        try {
            final var real = directory.toRealPath();
            if (Files.isDirectory(real)) {
                return real;
            }
        } catch (final IOException | RuntimeException ignored) {
            // Avoid leaking paths in diagnostics.
        }
        throw failure("ACP working directory is unavailable");
    }

    private <T> T decode(final Class<T> type, final Map<String, Object> payload) {
        try {
            return json.fromString(type, json.toString(payload));
        } catch (final RuntimeException ignored) {
            throw failure("ACP peer returned an invalid protocol payload");
        }
    }

    private static Map<String, Object> immutable(final Map<String, Object> data) {
        return Collections.unmodifiableMap(new HashMap<>(data));
    }

    static Failure failure(final String message) {
        return new Failure(message);
    }

    static RuntimeException propagate(final Throwable error) {
        if (error instanceof java.util.concurrent.CompletionException completion && completion.getCause() != null) {
            return propagate(completion.getCause());
        }
        return error instanceof Failure failure ? failure : failure("ACP operation failed");
    }

    public static class Failure extends RuntimeException {
        private Failure(final String message) {
            super(message);
        }
    }

    public static final class RpcFailure extends Failure {
        private final int code;
        private final String quotaMessage;
        private final AcpQuota.Exceeded quotaExceeded;

        RpcFailure(final int code, final String message, final Object data) {
            this(
                    code,
                    authRequired(code)
                            ? "ACP authentication required. Sign in or configure credentials using the ACP"
                                    + " agent's own CLI or setup instructions, then retry."
                            : code == -32003
                                    ? "The ACP account quota was exceeded."
                                    : "ACP peer rejected the request (JSON-RPC " + code + ")",
                    code == -32003 ? message.substring(0, Math.min(message.length(), 4096)) : null,
                    code == -32003 ? AcpQuota.exceeded(data) : null);
        }

        private static boolean authRequired(final int code) {
            // Agent-specific errors (e.g. 1001) can indicate other setup failures.
            return code == -32000;
        }

        private RpcFailure(final int code, final String message) {
            this(code, message, null, null);
        }

        private RpcFailure(
                final int code,
                final String message,
                final String quotaMessage,
                final AcpQuota.Exceeded quotaExceeded) {
            super(message);
            this.code = code;
            this.quotaMessage = quotaMessage;
            this.quotaExceeded = quotaExceeded;
        }

        String quotaMessage() {
            return quotaMessage;
        }

        public AcpQuota.Exceeded quotaExceeded() {
            return quotaExceeded;
        }

        public int code() {
            return code;
        }
    }

    public static final class RestoreUnsupported extends Failure {
        private RestoreUnsupported() {
            super("ACP peer does not support session restore");
        }
    }

    public static final class RemoteSessionMissing extends Failure {
        private RemoteSessionMissing() {
            super("ACP remote session is no longer available");
        }
    }

    static final class DeadlineExceeded extends Failure {
        DeadlineExceeded() {
            super("ACP setup request timed out");
        }
    }

    public static final class CancellationUnsettled extends Failure {
        private CancellationUnsettled() {
            super("ACP cancellation did not settle; remote work may continue. This binding was" + " quarantined.");
        }
    }

    /** Remote IDs and raw payloads are runtime-only; don't log or expose them directly. */
    public record Update(Map<String, Object> payload, boolean historical) {}

    private static boolean sessionFeedback(final Update update) {
        final var type = update.payload().get("sessionUpdate");
        return !update.historical() && ("notice".equals(type) || "session_info_update".equals(type));
    }

    public record Permission(Map<String, Object> payload, List<String> optionIds) {}

    public interface Listener {
        default void onUpdate(final Update update) {}

        /** The wire result may have optional fields not modeled by the protocol record. */
        default void onPromptResult(final Map<String, Object> result) {}

        /** Return the selected opaque ID, or null/a failed stage to cancel. Called off the wire reader. */
        default CompletionStage<String> onPermission(final Permission permission) {
            return CompletableFuture.completedFuture(null);
        }
    }

    public enum Cancellation {
        IDLE,
        SETTLED,
        QUARANTINED
    }

    private static final class Establishing {
        private final String restoreId;
        private final List<Update> updates = new ArrayList<>();
        private String earlyId;
        private int bufferedBytes;
        private boolean overflow;

        private Establishing(final String restoreId) {
            this.restoreId = restoreId;
        }

        private void update(final String id, final Update update, final int size) {
            if (restoreId != null && !id.equals(restoreId)) {
                return;
            }
            if (earlyId == null) {
                earlyId = id;
            }
            if (!earlyId.equals(id)) {
                overflow = true;
            } else if (restoreId == null
                    || (update.payload().get("sessionUpdate") instanceof String type && CONTROLS.contains(type))) {
                if (updates.size() == MAX_EARLY_UPDATES || bufferedBytes + size > MAX_EARLY_BYTES) {
                    overflow = true;
                } else {
                    bufferedBytes += size;
                    updates.add(new Update(update.payload(), restoreId != null));
                }
            }
        }
    }

    /** Private remote conversation, bound to this generation. Close never deletes remote history. */
    public final class Binding implements AutoCloseable {
        private final String id;
        private final Path cwd;
        private final Map<String, Object> initialState;
        private final List<Update> initialUpdates;
        private final ThreadPoolExecutor events = new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(128),
                Thread.ofVirtual().name("acp-session-events").factory());
        private boolean active = true;
        private final LinkedHashSet<String> retiredTools = new LinkedHashSet<>();
        private Turn turn;
        private AcpControls controls;
        private Set<String> commands = Set.of();
        private Runnable controlsListener;
        private Runnable quotaListener;
        private boolean quotaEventPending;
        private boolean controlsEventPending;
        private Consumer<Update> feedbackListener;
        private List<Update> pendingFeedback = new ArrayList<>();
        private int pendingFeedbackBytes;
        private long modeUpdateSequence;
        private AcpWire.Call optionCall;

        private Binding(
                final String id,
                final Path cwd,
                final Map<String, Object> initialState,
                final List<Update> initialUpdates) {
            this.id = id;
            this.cwd = cwd;
            this.initialState = initialState;
            this.initialUpdates = initialUpdates;
            this.controls = AcpControls.initial(initialState);
            applyCommands(initialState);
            for (final var update : initialUpdates) {
                applyControls(update);
                if (sessionFeedback(update)) {
                    pendingFeedback.add(update);
                }
            }
        }

        public String remoteSessionId() {
            return id;
        }

        public Path cwd() {
            return cwd;
        }

        public Map<String, Object> initialState() {
            return initialState;
        }

        /** Bounded early updates; restore exposes only historical control updates, not replayed content. */
        public List<Update> initialUpdates() {
            return initialUpdates;
        }

        boolean codex() {
            return codex;
        }

        AcpQuota accountQuota() {
            lock.lock();
            try {
                return active && supportsQuota && wire.isOpen() ? quota : null;
            } finally {
                lock.unlock();
            }
        }

        void onQuotaChanged(final Runnable listener) {
            lock.lock();
            try {
                if (active && supportsQuota) {
                    quotaListener = listener;
                    if (quota != null) {
                        quotaChanged();
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        private void quotaChanged() {
            if (quotaListener != null && !quotaEventPending) {
                quotaEventPending = true;
                dispatch(() -> {
                    final Runnable listener;
                    lock.lock();
                    try {
                        quotaEventPending = false;
                        listener = active ? quotaListener : null;
                    } finally {
                        lock.unlock();
                    }
                    if (listener != null) {
                        listener.run();
                    }
                });
            }
        }

        /** Read the latest remote selectors without initiating any ACP request. */
        public AcpControls controls() {
            lock.lock();
            try {
                return isActive() ? controls : AcpControls.empty();
            } finally {
                lock.unlock();
            }
        }

        Set<String> commands() {
            lock.lock();
            try {
                return isActive() ? commands : Set.of();
            } finally {
                lock.unlock();
            }
        }

        /** Live session feedback outside a prompt, never replayed conversation content. */
        void onSessionFeedback(final Consumer<Update> listener) {
            lock.lock();
            try {
                if (active) {
                    feedbackListener = listener;
                    final var pending = pendingFeedback;
                    pendingFeedback = List.of();
                    pendingFeedbackBytes = 0;
                    for (final var update : pending) {
                        dispatchFeedback(listener, update);
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        /** Replace the listener for subsequent control changes, including while idle. Invoked off the wire reader. */
        public void onControls(final Runnable listener) {
            lock.lock();
            try {
                if (active) {
                    controlsListener = listener;
                }
            } finally {
                lock.unlock();
            }
        }

        /** Set an advertised option for this session and wait for its bounded ACP acknowledgement. */
        public void setOption(final String id, final String value) {
            final CompletableFuture<Void> ready;
            lock.lock();
            try {
                if (!isActive()) {
                    throw failure("ACP binding is closed");
                }
                if (turn != null || optionCall != null) {
                    throw failure("ACP session already has a request in flight");
                }
                final var selection = controls.select(id, value, this.id);
                final var modeSequence = modeUpdateSequence;
                final var call = wire.request(
                        selection.legacyMode() ? "session/set_mode" : "session/set_config_option", selection.params());
                optionCall = call;
                call.deadline(deadlines.startupMillis(), timer, wire);
                // Integrate the response in reader order, before a subsequent session/update can run.
                ready = call.result().handle((response, error) -> {
                    lock.lock();
                    try {
                        if (optionCall != call || !isActive()) {
                            throw failure("ACP binding is closed");
                        }
                        optionCall = null;
                        if (error != null) {
                            throw propagate(error);
                        }
                        if (!selection.legacyMode()) {
                            if (!(response.get("configOptions") instanceof List<?> configOptions)) {
                                throw failure("ACP peer did not return updated session options");
                            }
                            replaceControls(controls.configuration(configOptions));
                        } else if (modeSequence == modeUpdateSequence) {
                            // Legacy set_mode has no returned value. A notification during the call wins.
                            replaceControls(controls.mode(value));
                        }
                        return null;
                    } finally {
                        lock.unlock();
                    }
                });
            } finally {
                lock.unlock();
            }
            try {
                ready.join();
            } catch (final RuntimeException error) {
                throw propagate(error);
            }
        }

        public boolean isActive() {
            lock.lock();
            try {
                return active && wire.isOpen();
            } finally {
                lock.unlock();
            }
        }

        /** One request, no retries or generation timeout. Call {@link #cancel()} to stop it. */
        public CompletionStage<PromptResult> prompt(final String text, final Listener listener) {
            java.util.Objects.requireNonNull(text, "text");
            java.util.Objects.requireNonNull(listener, "listener");
            lock.lock();
            try {
                if (!isActive()) {
                    throw failure("ACP binding is closed");
                }
                if (turn != null) {
                    throw failure("ACP session already has a prompt in flight");
                }
                if (optionCall != null) {
                    throw failure("ACP session already has an option change in flight");
                }
                final var current = new Turn(listener);
                turn = current;
                current.call = wire.request("session/prompt", new Prompt(id, List.of(Content.text(text))));
                current.call.result().whenComplete((result, error) -> finish(current, result, error));
                return current.result.minimalCompletionStage();
            } finally {
                lock.unlock();
            }
        }

        private void finish(final Turn current, final Map<String, Object> result, final Throwable error) {
            lock.lock();
            try {
                if (turn != current || current.settled) {
                    return;
                }
                current.settled = true;
                cancelPermissions(current);
                if (current.stopping) {
                    completeAsync(current.cancellation, Cancellation.SETTLED, null);
                }
                final Runnable deliver = () -> dispatch(() -> {
                    lock.lock();
                    try {
                        if (turn != current) {
                            return;
                        }
                    } finally {
                        lock.unlock();
                    }
                    PromptResult decoded = null;
                    Throwable failure = null;
                    try {
                        if (error != null) {
                            throw propagate(error);
                        }
                        decoded = decode(PromptResult.class, result);
                        if (decoded.stopReason() == null) {
                            throw failure("ACP peer returned no prompt stop reason");
                        }
                        current.listener.onPromptResult(immutable(result));
                    } catch (final RuntimeException | Error invalid) {
                        failure = invalid;
                    }
                    lock.lock();
                    try {
                        // Keep the prompt reachable by release() while the listener is running.
                        if (turn != current) {
                            return;
                        }
                        retiredTools.addAll(current.openTools);
                        while (retiredTools.size() > MAX_RETIRED_TOOLS) {
                            retiredTools.removeFirst();
                        }
                        turn = null;
                    } finally {
                        lock.unlock();
                    }
                    if (failure == null) {
                        current.result.complete(decoded);
                    } else {
                        current.result.completeExceptionally(failure);
                    }
                });
                if (!current.stopping
                        && error == null
                        && "end_turn".equals(result.get("stopReason"))
                        && !current.openTools.isEmpty()) {
                    // Some peers flush their final tool reports after the v1 prompt reply. Keep
                    // only known calls routable briefly; do not wait indefinitely for missing reports.
                    current.deliverAfterTools = deliver;
                    current.toolDeadline = timer.schedule(
                            () -> {
                                lock.lock();
                                try {
                                    finishToolDrain(current);
                                } finally {
                                    lock.unlock();
                                }
                            },
                            TOOL_DRAIN_MILLIS,
                            TimeUnit.MILLISECONDS);
                } else {
                    deliver.run();
                }
            } finally {
                lock.unlock();
            }
        }

        private void finishToolDrain(final Turn current) {
            if (turn == current && current.deliverAfterTools != null) {
                final var deliver = current.deliverAfterTools;
                current.deliverAfterTools = null;
                current.toolDeadline.cancel(false);
                deliver.run();
            }
        }

        private void update(final Update update, final int size) {
            applyControls(update);
            final var current = turn;
            final var payload = update.payload();
            final var kind = payload.get("sessionUpdate");
            final var toolId = ("tool_call".equals(kind) || "tool_call_update".equals(kind))
                            && payload.get("toolCallId") instanceof String candidate
                            && !candidate.isBlank()
                    ? candidate
                    : null;
            if (current != null
                    && (!current.settled
                            || (current.deliverAfterTools != null
                                    && "tool_call_update".equals(kind)
                                    && current.openTools.contains(toolId)))) {
                if (toolId != null) {
                    // A late completion must not become an update-only call in the next prompt.
                    // An explicit new start may reuse an ID.
                    if ("tool_call".equals(kind)) {
                        retiredTools.remove(toolId);
                    } else if (retiredTools.contains(toolId)) {
                        return;
                    }
                    final var status = payload.get("status");
                    if ("completed".equals(status) || "failed".equals(status)) {
                        current.openTools.remove(toolId);
                        current.finishedTools.add(toolId);
                    } else if (!current.finishedTools.contains(toolId)) {
                        current.openTools.add(toolId);
                    }
                }
                dispatch(() -> {
                    lock.lock();
                    try {
                        if (turn != current) {
                            return;
                        }
                    } finally {
                        lock.unlock();
                    }
                    current.listener.onUpdate(update);
                });
                if (current.openTools.isEmpty()) {
                    finishToolDrain(current);
                }
            } else if (sessionFeedback(update)) {
                final var listener = feedbackListener;
                if (listener != null) {
                    dispatchFeedback(listener, update);
                } else if (pendingFeedback.size() < MAX_EARLY_UPDATES
                        && pendingFeedbackBytes + size <= MAX_EARLY_BYTES) {
                    // session/new can be followed immediately by live feedback before the delegate attaches.
                    pendingFeedback.add(update);
                    pendingFeedbackBytes += size;
                }
            }
        }

        private void dispatchFeedback(final Consumer<Update> listener, final Update update) {
            dispatch(() -> {
                if (isActive()) {
                    listener.accept(update);
                }
            });
        }

        private void applyControls(final Update update) {
            final var payload = update.payload();
            if ("config_option_update".equals(payload.get("sessionUpdate"))) {
                replaceControls(controls.configuration(payload.get("configOptions")));
            } else if ("current_mode_update".equals(payload.get("sessionUpdate"))
                    && payload.get("currentModeId") instanceof String mode) {
                ++modeUpdateSequence;
                replaceControls(controls.mode(mode));
            } else if ("available_commands_update".equals(payload.get("sessionUpdate"))) {
                applyCommands(payload);
            }
        }

        private void applyCommands(final Map<String, Object> payload) {
            if (payload.get("availableCommands") instanceof List<?> available) {
                final var names = new HashSet<String>();
                for (final var option : available) {
                    if (option instanceof Map<?, ?> command
                            && command.get("name") instanceof String name
                            && COMMAND.matcher(name).matches()) {
                        names.add(name);
                    }
                }
                if (!commands.equals(names)) {
                    commands = Set.copyOf(names);
                    controlsChanged();
                }
            }
        }

        private void replaceControls(final AcpControls next) {
            final var changed = !controls.options().equals(next.options());
            controls = next;
            if (changed) {
                controlsChanged();
            }
        }

        private void controlsChanged() {
            if (controlsListener != null && !controlsEventPending) {
                // A slow observer needs only the latest snapshot; keep consecutive updates bounded.
                controlsEventPending = true;
                dispatch(() -> {
                    final Runnable listener;
                    lock.lock();
                    try {
                        controlsEventPending = false;
                        listener = active ? controlsListener : null;
                    } finally {
                        lock.unlock();
                    }
                    if (listener != null) {
                        listener.run();
                    }
                });
            }
        }

        private void permission(final AcpWire.Envelope envelope) {
            final var current = turn;
            final var rpcId = envelope.id() instanceof Number ? AcpWire.integer(envelope.id()) : envelope.id();
            if (current.settled || current.seenPermissions.size() >= 256) {
                wire.reply(envelope.id(), CANCELLED);
                return;
            }
            if (!current.seenPermissions.add(rpcId)) {
                // A duplicate while unanswered is one RPC, not a second decision.
                return;
            }
            final var ids = new HashSet<String>();
            final var options = new ArrayList<String>();
            if (envelope.params().get("options") instanceof List<?> offered) {
                for (final var value : offered) {
                    if (!(value instanceof Map<?, ?> option)
                            || !(option.get("optionId") instanceof String optionId)
                            || optionId.isBlank()
                            || !ids.add(optionId)) {
                        options.clear();
                        break;
                    }
                    options.add(optionId);
                }
            }
            if (options.isEmpty()) {
                wire.reply(envelope.id(), CANCELLED);
                return;
            }
            final var allowed = List.copyOf(options);
            current.permissions.put(rpcId, envelope.id());
            dispatch(() -> {
                lock.lock();
                try {
                    if (!current.permissions.containsKey(rpcId)) {
                        return;
                    }
                } finally {
                    lock.unlock();
                }
                try {
                    final var decision =
                            current.listener.onPermission(new Permission(immutable(envelope.params()), allowed));
                    if (decision != null) {
                        decision.whenComplete((selected, error) -> answer(
                                current,
                                rpcId,
                                error == null && selected != null && allowed.contains(selected) ? selected : null));
                        return;
                    }
                } catch (final RuntimeException ignored) {
                    // A UI failure cannot grant permission.
                }
                answer(current, rpcId, null);
            });
        }

        private void answer(final Turn current, final Object rpcId, final String selected) {
            lock.lock();
            try {
                final var wireId = current.permissions.remove(rpcId);
                if (wireId != null) {
                    wire.reply(
                            wireId,
                            selected == null
                                    ? CANCELLED
                                    : Map.of("outcome", Map.of("outcome", "selected", "optionId", selected)));
                }
            } finally {
                lock.unlock();
            }
        }

        private void cancelPermissions(final Turn current) {
            current.permissions.values().forEach(rpcId -> wire.reply(rpcId, CANCELLED));
            current.permissions.clear();
        }

        private void dispatch(final Runnable action) {
            try {
                events.execute(action);
            } catch (final RejectedExecutionException ignored) {
                release(failure("ACP session event queue exceeded its limit"), true);
            }
        }

        /** Send Stop to this session only, with a bounded wait for the prompt response. */
        public CompletionStage<Cancellation> cancel() {
            lock.lock();
            try {
                final var current = turn;
                if (current == null) {
                    return CompletableFuture.completedStage(Cancellation.IDLE);
                }
                if (current.settled) {
                    finishToolDrain(current);
                    return CompletableFuture.completedStage(Cancellation.IDLE);
                }
                if (!current.stopping) {
                    current.stopping = true;
                    wire.notify("session/cancel", new Session(id));
                    cancelPermissions(current);
                    final var timeout = timer.schedule(
                            () -> {
                                lock.lock();
                                try {
                                    if (turn == current && !current.settled) {
                                        release(new CancellationUnsettled(), false);
                                    }
                                } finally {
                                    lock.unlock();
                                }
                            },
                            deadlines.cancelMillis(),
                            TimeUnit.MILLISECONDS);
                    current.cancellation.whenComplete((ignored, error) -> timeout.cancel(false));
                }
                return current.cancellation.minimalCompletionStage();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                release(failure("ACP binding closed"), true);
            } finally {
                lock.unlock();
            }
        }

        private void peerDisconnected() {
            final var reason = failure("ACP peer disconnected");
            if (turn == null || !turn.settled) {
                release(reason, false);
                return;
            }
            // EOF can follow a terminal update or response already queued by the reader. Complete
            // the prompt in that same order instead of discarding the frames when closing the binding.
            finishToolDrain(turn);
            dispatch(() -> {
                lock.lock();
                try {
                    release(reason, false);
                } finally {
                    lock.unlock();
                }
            });
        }

        private void release(final Failure reason, final boolean notifyPeer) {
            if (!active) {
                return;
            }
            active = false;
            bindings.remove(id, this);
            retired.add(id);
            controlsListener = null;
            final var quotaReleased = quotaListener;
            quotaListener = null;
            if (quotaReleased != null && quota != null) {
                Thread.startVirtualThread(quotaReleased);
            }
            controls = AcpControls.empty();
            commands = Set.of();
            feedbackListener = null;
            pendingFeedback = List.of();
            if (optionCall != null) {
                final var call = optionCall;
                optionCall = null;
                wire.abandon(call, reason);
            }
            final var current = turn;
            turn = null;
            if (current != null) {
                if (current.toolDeadline != null) {
                    current.toolDeadline.cancel(false);
                }
                if (notifyPeer && !current.stopping && !current.settled) {
                    wire.notify("session/cancel", new Session(id));
                }
                cancelPermissions(current);
                wire.abandon(current.call, reason);
                completeAsync(current.result, null, reason);
                completeAsync(
                        current.cancellation,
                        reason instanceof CancellationUnsettled ? Cancellation.QUARANTINED : Cancellation.SETTLED,
                        null);
            }
            if (notifyPeer && wire.isOpen() && supports("close")) {
                // Best-effort opt-in cleanup; never substitute session/delete or close the shared wire on
                // RPC errors.
                wire.request("session/close", new Session(id)).deadline(deadlines.startupMillis(), timer, wire);
            }
            events.shutdownNow();
            changed.run();
        }
    }

    private static <T> void completeAsync(final CompletableFuture<T> result, final T value, final Throwable error) {
        Thread.startVirtualThread(() -> {
            if (error == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(error);
            }
        });
    }

    private static final class Turn {
        private final Listener listener;
        private final CompletableFuture<PromptResult> result = new CompletableFuture<>();
        private final CompletableFuture<Cancellation> cancellation = new CompletableFuture<>();
        private final Set<Object> seenPermissions = new HashSet<>();
        private final Map<Object, Object> permissions = new HashMap<>();
        private final Set<String> openTools = new HashSet<>();
        private final Set<String> finishedTools = new HashSet<>();
        private Runnable deliverAfterTools;
        private ScheduledFuture<?> toolDeadline;
        private AcpWire.Call call;
        private boolean stopping;
        private boolean settled;

        private Turn(final Listener listener) {
            this.listener = listener;
        }
    }
}
