/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieHttpsConfiguration;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.execution.BestieScratch;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.configuration.HttpClientCertificateConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.WorkerControlConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.runtime.Cancellations;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialResolver;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolDiagnosticException;
import io.yupiik.ia.agent.core.tools.custom.CustomExecutableTool;
import io.yupiik.ia.agent.core.tools.custom.CustomToolCatalog;
import io.yupiik.ia.agent.core.tools.custom.CustomToolDescriptor;
import io.yupiik.ia.agent.core.wiring.HttpClientProducer.RestrictedHttps;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Controller-only executable authority. Worker sessions receive descriptors, never this service or its resolver. */
public final class BestieCustomTools implements AutoCloseable {
    public static final String PIN = "bestie.custom-tools.v1";
    static final String COMMAND_PIN = "bestie.controller-custom-command.v1";
    private static final Set<String> CODES = Set.of(
            "INPUT_LIMIT",
            "OUTPUT_LIMIT",
            "TIMEOUT",
            "CANCELLED",
            "INVALID_OUTPUT",
            "INVOCATION_FAILED",
            "EXIT_NONZERO");
    private static final Pattern EXIT =
            Pattern.compile("(EXIT_NONZERO|SNAP_CONFINEMENT): process exited with status (-?[0-9]{1,10})");
    private static final HttpClientCertificateConfiguration DEFAULT_CERTIFICATES =
            new HttpClientCertificateConfiguration(true, List.of());
    private final Supplier<BestieConfigurationService.Resolved> configuration;
    private final CodingAgentConfiguration runtime;
    private final CustomToolCatalog catalog;
    private final JsonMapper mapper;
    private final String startupRevision;
    private final UnaryOperator<String> sanitize;
    private final BestieWorkerCredentials credentials;
    private final BestieScratch scratch;
    private final BestieHttpsConfiguration httpsLimits;
    private final RestrictedHttps restrictedHttps;
    private final HttpsRead httpsRead = new HttpsRead();
    private final AtomicBoolean closed = new AtomicBoolean();

    public BestieCustomTools(
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final CodingAgentConfiguration runtime,
            final CustomToolCatalog catalog,
            final JsonMapper mapper) {
        this(configuration, runtime, catalog, mapper, UnaryOperator.identity());
    }

    public BestieCustomTools(
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final CodingAgentConfiguration runtime,
            final CustomToolCatalog catalog,
            final JsonMapper mapper,
            final UnaryOperator<String> sanitize) {
        this(configuration, runtime, catalog, mapper, sanitize, BestieWorkerCredentials.unavailable(mapper), null);
    }

    public BestieCustomTools(
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final CodingAgentConfiguration runtime,
            final CustomToolCatalog catalog,
            final JsonMapper mapper,
            final UnaryOperator<String> sanitize,
            final BestieWorkerCredentials credentials,
            final BestieScratch scratch) {
        this(configuration, runtime, catalog, mapper, sanitize, credentials, scratch, null);
    }

    public BestieCustomTools(
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final CodingAgentConfiguration runtime,
            final CustomToolCatalog catalog,
            final JsonMapper mapper,
            final UnaryOperator<String> sanitize,
            final BestieWorkerCredentials credentials,
            final BestieScratch scratch,
            final BestieHttpsConfiguration limits) {
        this.configuration = Objects.requireNonNull(configuration);
        this.runtime = Objects.requireNonNull(runtime);
        this.catalog = Objects.requireNonNull(catalog);
        this.mapper = Objects.requireNonNull(mapper);
        final var resolved = configuration.get();
        this.startupRevision = runtimeRevision(resolved);
        this.sanitize = Objects.requireNonNull(sanitize);
        this.credentials = Objects.requireNonNull(credentials);
        this.scratch = scratch;
        this.httpsLimits = limits == null ? resolved.settings().execution().https() : limits;
        this.restrictedHttps =
                new RestrictedHttps(runtime.httpClient(), Duration.ofSeconds(httpsLimits.maxTimeoutSeconds()));
    }

    /** Borrowed transport; its lifecycle belongs to this controller service. */
    public RestrictedHttps restrictedHttps() {
        require(!closed.get());
        return restrictedHttps;
    }

    public BestieHttpsConfiguration httpsLimits() {
        return httpsLimits;
    }

    /** Check only the HTTPS settings shared with managed connections, not custom executable settings. */
    public void checkHttpsConfiguration() {
        require(!closed.get());
        checkHttpsConfiguration(configuration.get());
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try (restrictedHttps) {
                httpsRead.close();
            }
        }
    }

    @JsonModel
    public record Selection(List<CustomToolDescriptor> descriptors, String configurationRevision) {
        public Selection {
            descriptors = List.copyOf(descriptors);
        }
    }

    /** Called only after policy AND agent AND task ceilings have been checked by admission. */
    public Selection select(final TaskDefinition task) {
        require(!closed.get());
        final var selected = new ArrayList<CustomToolDescriptor>();
        for (final var name : task.restrictions().tools()) {
            final var tool = catalog.find(name);
            if (tool != null) {
                require(!"PLAN".equals(task.mode()) || tool.readonly());
                require(runtime.sandbox() != null
                        && runtime.sandbox().trustedIntegrations() != null
                        && runtime.sandbox().trustedIntegrations().contains("custom:" + name));
                selected.add(tool.descriptor());
            }
        }
        if (selected.isEmpty()) {
            return new Selection(List.of(), "");
        }
        final var live = configuration.get();
        final var revision = runtimeRevision(live);
        require(startupRevision.equals(revision));
        require(currentDefinitions(live).equals(runtime.tools().custom()));
        final var liveSandbox = object(live.effective().getOrDefault("sandbox", Map.of()));
        final var liveTrust = liveSandbox.getOrDefault("trustedIntegrations", List.of());
        require(liveTrust instanceof List<?>);
        require(selected.stream().allMatch(item -> ((List<?>) liveTrust).contains("custom:" + item.name())));
        require(live.settings().customTools() != null
                && live.settings().customTools().enabled());
        // The entire trusted raw runtime is pinned, including executable settings not present in descriptors.
        // Existing runtime instances do not hot reload. A changed definition requires a fresh runtime/admission.
        final var selection = new Selection(selected, revision);
        if (!hasHttpsRead(selection)) {
            return selection;
        }
        checkHttpsConfiguration(live);
        final var trustId = restrictedHttps().trustId();
        if (trustId.isEmpty() && httpsLimits.equals(BestieHttpsConfiguration.DEFAULT)) {
            return selection;
        }
        // Bind HTTPS-only settings to the existing selection pin without exposing trust material.
        return new Selection(
                selected,
                BestieConfigurationFingerprint.digest(
                        mapper,
                        Map.of(
                                "runtime",
                                revision,
                                "trustId",
                                trustId,
                                "maxTimeoutSeconds",
                                httpsLimits.maxTimeoutSeconds(),
                                "maxResponseBytes",
                                httpsLimits.maxResponseBytes())));
    }

    public void revalidate(final RunSpec spec) {
        final var retained = selection(spec, mapper);
        final var current = select(spec.task());
        require(current.equals(retained));
        final var command = controllerCommand(spec, mapper);
        if (hasHttpsRead(current)) {
            require(command != null && HttpsRead.CONTRACT.equals(command.operation()));
        }
        if (command != null) {
            final var worker =
                    mapper.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY));
            final var task = spec.task();
            require(worker.credentials().isEmpty() && !worker.tools().contains("bash"));
            require(command.equals(selectCommand(task, worker, current, command.grants())));
            credentials.checkPolicy(task.executionPolicy(), command.grants());
            credentials.check(task.modelRef(), command.grants());
        }
    }

    /** Retained metadata only. Never used to build the worker's command policy. */
    @JsonModel
    public record ControllerCommand(List<SandboxCredentialGrant> grants, String operation, String readUrl) {
        public ControllerCommand(final List<SandboxCredentialGrant> grants) {
            this(grants, null, null);
        }

        public ControllerCommand {
            grants = List.copyOf(grants);
        }
    }

    static ControllerCommand controllerCommand(final RunSpec spec, final JsonMapper mapper) {
        final var content = spec.pins().get(COMMAND_PIN);
        if (content == null) {
            return null;
        }
        require(content.getBytes(StandardCharsets.UTF_8).length <= 128 * 1024);
        return mapper.fromString(ControllerCommand.class, content);
    }

    boolean hasHttpsRead(final Selection selected) {
        return !selected.descriptors().isEmpty()
                && runtime.tools().custom().stream()
                        .anyMatch(tool -> HttpsRead.BINARY.equals(tool.binary())
                                && selected.descriptors().stream()
                                        .anyMatch(item -> tool.name().equals(item.name())));
    }

    ControllerCommand selectCommand(
            final TaskDefinition task,
            final WorkerSessionPin worker,
            final Selection selected,
            final List<SandboxCredentialGrant> grants) {
        require(scratch != null
                && "Linux".equals(System.getProperty("os.name"))
                && "BUILD".equals(task.mode())
                && runtime.mode() == AgentMode.BUILD
                && worker.sandbox().enabled()
                && worker.sandbox().unix().socketBridges().isEmpty()
                && !worker.repositoryControl()
                && !worker.tools().contains("bash")
                && worker.credentials().isEmpty()
                && selected.descriptors().size() == 1
                && selected.descriptors().getFirst().readonly());
        final var name = selected.descriptors().getFirst().name();
        require(worker.tools().contains(name)
                && worker.sandbox().trustedIntegrations().contains("custom:" + name));
        final var config = runtime.tools().custom().stream()
                .filter(item -> name.equals(item.name()))
                .findFirst()
                .orElseThrow();
        require(config.enabled()
                && config.readonly()
                && config.environment().inherit().isEmpty()
                && config.environment().set().isEmpty());
        if (HttpsRead.BINARY.equals(config.binary())) {
            require(config.args().size() == 1);
            final var url = config.args().getFirst();
            require(HttpsRead.allowed(url, worker.domains())
                    && (grants.isEmpty() || url.equals(credentials.readUrl(task.modelRef(), grants))));
            return new ControllerCommand(grants, HttpsRead.CONTRACT, url);
        }
        require(!grants.isEmpty());
        final var workspace = Path.of(worker.workspace());
        final var binary = Path.of(config.binary());
        require((task.workspace() == null
                        || worker.workspace().equals(task.workspace().path()))
                && binary.startsWith(workspace)
                && !binary.equals(workspace)
                && config.binary().equals(binary.toString())
                && (config.directory() == null
                        || config.directory().isEmpty()
                        || config.directory().equals(worker.workspace())));
        final var argv = new ArrayList<String>();
        argv.add(config.binary());
        argv.addAll(config.args());
        require(grants.stream().allMatch(grant -> argv.equals(grant.exactArgv())));
        try {
            require(workspace.equals(workspace.toRealPath())
                    && binary.equals(binary.toRealPath())
                    && Files.isRegularFile(binary)
                    && Files.isExecutable(binary));
        } catch (final IOException unavailable) {
            throw new SecurityException("Controller command unavailable");
        }
        return new ControllerCommand(grants);
    }

    public WorkerControlConfiguration controlConfiguration() {
        return runtime.tools().workerControl();
    }

    public static Selection selection(final RunSpec spec, final JsonMapper mapper) {
        final var content = spec.pins().get(PIN);
        if (content == null) {
            return new Selection(List.of(), "");
        }
        require(content.getBytes(StandardCharsets.UTF_8).length <= 128 * 1024);
        return mapper.fromString(Selection.class, content);
    }

    /** Caller owns authenticated sequence/replay checks and the durable budget reservation. */
    public WorkerCustomToolProtocol.Result invoke(
            final RunSpec spec, final WorkerCustomToolProtocol.Invocation invocation, final Runnable checkAuthority) {
        return invoke(spec, invocation, checkAuthority, () -> {});
    }

    public WorkerCustomToolProtocol.Result invoke(
            final RunSpec spec,
            final WorkerCustomToolProtocol.Invocation invocation,
            final Runnable checkAuthority,
            final Runnable beforeLaunch) {
        return invoke(spec, invocation, checkAuthority, beforeLaunch, ignored -> {});
    }

    public enum InvocationPhase {
        BEFORE_START,
        BEFORE_LAUNCH_INTENT,
        AFTER_LAUNCH_INTENT,
        EXECUTION,
        RESULT_HANDLING
    }

    /** Phase observations are local to the controller and never grant execution authority. */
    public WorkerCustomToolProtocol.Result invoke(
            final RunSpec spec,
            final WorkerCustomToolProtocol.Invocation invocation,
            final Runnable checkAuthority,
            final Runnable beforeLaunch,
            final java.util.function.Consumer<InvocationPhase> phase) {
        phase.accept(InvocationPhase.BEFORE_LAUNCH_INTENT);
        try {
            require(!closed.get());
            checkAuthority.run();
            revalidate(spec);
            final var descriptor = selection(spec, mapper).descriptors().stream()
                    .filter(item -> item.name().equals(invocation.name())
                            && item.revision().equals(invocation.revision()))
                    .findFirst()
                    .orElseThrow(() -> new SecurityException("Custom tool revoked"));
            if (invocation.arguments() == null
                    || mapper.toBytes(invocation.arguments()).length > WorkerCustomToolProtocol.MAX_ARGUMENT_BYTES) {
                return WorkerCustomToolProtocol.Result.failure("INPUT_LIMIT");
            }
            final var tool = catalog.find(descriptor.name());
            require(tool != null
                    && tool.getClass() == CustomExecutableTool.class
                    && descriptor.equals(tool.descriptor()));
            final var pin =
                    mapper.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY));
            final var workspace = Path.of(pin.workspace());
            final var command = controllerCommand(spec, mapper);
            if (command != null && !invocation.arguments().isEmpty()) {
                return WorkerCustomToolProtocol.Result.failure("INPUT_LIMIT");
            }
            if (Thread.currentThread().isInterrupted() || closed.get()) {
                return WorkerCustomToolProtocol.Result.failure("CANCELLED");
            }
            beforeLaunch.run();
            phase.accept(InvocationPhase.AFTER_LAUNCH_INTENT);
            if (command != null && HttpsRead.CONTRACT.equals(command.operation())) {
                final Runnable liveAuthority = () -> {
                    require(!closed.get());
                    checkAuthority.run();
                    revalidate(spec);
                };
                if (Thread.currentThread().isInterrupted() || closed.get()) {
                    return WorkerCustomToolProtocol.Result.failure("CANCELLED");
                }
                liveAuthority.run();
                final var token = command.grants().isEmpty()
                        ? null
                        : credentials.bearerToken(
                                spec.task().modelRef(),
                                spec.task().executionPolicy(),
                                command.grants().getFirst());
                final var config = runtime.tools().custom().stream()
                        .filter(item -> descriptor.name().equals(item.name()))
                        .findFirst()
                        .orElseThrow();
                final var maxOutputBytes = Math.min(config.maxOutputBytes(), httpsLimits.maxResponseBytes());
                final var control = controlConfiguration();
                phase.accept(InvocationPhase.EXECUTION);
                final var output = httpsRead.get(
                        restrictedHttps().shared(),
                        command.readUrl(),
                        token,
                        liveAuthority,
                        control == null ? 100 : control.authorityCheckIntervalMillis(),
                        Math.min(config.timeoutSeconds(), httpsLimits.maxTimeoutSeconds()),
                        maxOutputBytes);
                phase.accept(InvocationPhase.RESULT_HANDLING);
                if (Thread.currentThread().isInterrupted() || closed.get()) {
                    return WorkerCustomToolProtocol.Result.failure("CANCELLED");
                }
                if (output == null) {
                    return WorkerCustomToolProtocol.Result.failure("INVOCATION_FAILED");
                }
                final var safe = sanitize.apply(output);
                if (safe == null
                        || (token != null && safe.contains(token))
                        || safe.getBytes(StandardCharsets.UTF_8).length
                                > Math.min(maxOutputBytes, WorkerCustomToolProtocol.MAX_RESULT_BYTES)) {
                    return WorkerCustomToolProtocol.Result.failure("OUTPUT_LIMIT");
                }
                liveAuthority.run();
                if (Thread.currentThread().isInterrupted() || closed.get()) {
                    return WorkerCustomToolProtocol.Result.failure("CANCELLED");
                }
                return new WorkerCustomToolProtocol.Result(safe, null, null, true, invocation.id());
            }
            final var permissions = new PermissionService(runtime, workspace);
            final var checkedAt = new AtomicLong(System.nanoTime());
            final var sandbox = command == null
                    ? new SessionSandbox(pin.sandbox(), workspace, workspace, permissions, Path.of(pin.taskDirectory()))
                    : commandSandbox(spec, pin, permissions, command, checkAuthority);
            try (sandbox) {
                // No worker services, paths, subagent identity or cancellation prose are trusted.
                final var context = new ToolContext(
                        "bestie-controller-custom",
                        null,
                        null,
                        permissions,
                        null,
                        null,
                        null,
                        null,
                        null,
                        () -> {
                            if (Thread.currentThread().isInterrupted() || closed.get()) {
                                return true;
                            }
                            final var now = System.nanoTime();
                            if (now - checkedAt.get()
                                    < TimeUnit.MILLISECONDS.toNanos(
                                            controlConfiguration().authorityCheckIntervalMillis())) {
                                return false;
                            }
                            checkedAt.set(now);
                            try {
                                checkAuthority.run();
                                revalidate(spec);
                                return false;
                            } catch (final RuntimeException revoked) {
                                return true;
                            }
                        },
                        null,
                        Cancellations.NEVER,
                        workspace,
                        sandbox);
                phase.accept(InvocationPhase.EXECUTION);
                final var result = command == null
                        ? tool.execute(invocation.arguments(), context)
                        : tool.executeControllerCommand(context, sandbox);
                phase.accept(InvocationPhase.RESULT_HANDLING);
                if (command != null) {
                    sandbox.close();
                    if (!sandbox.resourcesDrained()) {
                        return WorkerCustomToolProtocol.Result.failure("INVOCATION_FAILED");
                    }
                }
                if (result.output() == null
                        || result.output().getBytes(StandardCharsets.UTF_8).length
                                > WorkerCustomToolProtocol.MAX_RESULT_BYTES) {
                    return WorkerCustomToolProtocol.Result.failure("OUTPUT_LIMIT");
                }
                final var safeOutput = sanitize.apply(result.output());
                if (safeOutput == null
                        || safeOutput.getBytes(StandardCharsets.UTF_8).length
                                > WorkerCustomToolProtocol.MAX_RESULT_BYTES) {
                    return WorkerCustomToolProtocol.Result.failure("OUTPUT_LIMIT");
                }
                checkAuthority.run();
                revalidate(spec);
                if (context.isCancelled() || Thread.currentThread().isInterrupted()) {
                    return WorkerCustomToolProtocol.Result.failure("CANCELLED");
                }
                return new WorkerCustomToolProtocol.Result(safeOutput, null, null, result.success(), invocation.id());
            }
        } catch (final ToolDiagnosticException diagnostic) {
            final var message = diagnostic.getMessage();
            final var match = message == null ? null : EXIT.matcher(message);
            if (match != null && match.matches()) {
                try {
                    return new WorkerCustomToolProtocol.Result(null, match.group(1), Integer.valueOf(match.group(2)));
                } catch (final NumberFormatException invalid) {
                    return WorkerCustomToolProtocol.Result.failure("INVOCATION_FAILED");
                }
            }
            for (final var code : CODES) {
                if (message != null && message.startsWith(code + ":")) {
                    return WorkerCustomToolProtocol.Result.failure(code);
                }
            }
            return WorkerCustomToolProtocol.Result.failure("INVOCATION_FAILED");
        } catch (final RuntimeException denied) {
            return WorkerCustomToolProtocol.Result.failure("REVOKED");
        }
    }

    /** Historical classification only. Never resolves a secret or authorizes a new request. */
    public static boolean pinnedHttpsRead(final RunSpec spec, final JsonMapper mapper) {
        final var command = controllerCommand(spec, mapper);
        return command != null
                && HttpsRead.CONTRACT.equals(command.operation())
                && command.grants().size() <= 1
                && command.grants().stream().allMatch(grant -> grant.exactArgv() == null)
                && selection(spec, mapper).descriptors().size() == 1
                && selection(spec, mapper).descriptors().getFirst().readonly()
                && HttpsRead.allowed(
                        command.readUrl(),
                        mapper.fromString(WorkerSessionPin.class, spec.pins().get(WorkerSessionPin.KEY))
                                .domains());
    }

    private SessionSandbox commandSandbox(
            final RunSpec spec,
            final WorkerSessionPin pin,
            final PermissionService permissions,
            final ControllerCommand command,
            final Runnable checkAuthority) {
        final var workspace = Path.of(pin.workspace());
        final var directory = Path.of(pin.taskDirectory());
        final var layers = new ArrayList<>(pin.filesystem());
        layers.add(new SandboxFilesystemConfiguration(List.of(pin.workspace()), List.of(), List.of(), List.of()));
        final var narrow = spec.task().restrictions().filesystem();
        if (narrow != null) {
            layers.add(new SandboxFilesystemConfiguration(
                    narrow.allowRead(), narrow.allowWrite(), narrow.denyRead(), narrow.denyWrite()));
        }
        final var scope = scratch.createScope();
        try {
            final var policy = new TaskSandboxPolicy(
                    "bestie-custom-" + UUID.randomUUID(),
                    AgentMode.BUILD,
                    directory,
                    workspace,
                    scope,
                    Set.of(),
                    layers,
                    pin.domains(),
                    false,
                    List.of(),
                    SandboxCredentialResolver.DENY,
                    null,
                    pin.sandboxFilesystem() == null
                            ? null
                            : directory.getParent().getParent());
            final var bound =
                    credentials.bind(spec.task().modelRef(), spec.task().executionPolicy(), command.grants());
            return SessionSandbox.forControllerCommand(
                    pin.effectiveSandbox(), permissions, policy, command.grants(), grant -> {
                        checkAuthority.run();
                        revalidate(spec);
                        return bound.resolve(grant);
                    });
        } catch (final RuntimeException failure) {
            try {
                Files.deleteIfExists(scope); // Construction never launches or populates scratch.
            } catch (final IOException ignored) {
                // Leave an uncertain scope private.
            }
            throw failure;
        }
    }

    /** Compare normalized live definitions to the immutable startup catalog even on the first admission. */
    private List<CustomToolConfiguration> currentDefinitions(final BestieConfigurationService.Resolved resolved) {
        final var tools = object(resolved.effective().getOrDefault("tools", Map.of()));
        final var definitions = tools.getOrDefault("custom", List.of());
        require(definitions instanceof List<?>);
        final var result = new ArrayList<CustomToolConfiguration>();
        for (final var value : (List<?>) definitions) {
            final var fields = new HashMap<>(object(value));
            fields.putIfAbsent("args", List.of());
            fields.putIfAbsent("enabled", true);
            fields.putIfAbsent("readonly", false);
            fields.putIfAbsent("timeoutSeconds", 60);
            fields.putIfAbsent("maxInputBytes", 1048576);
            fields.putIfAbsent("maxOutputBytes", 1048576);
            fields.putIfAbsent("outputProtocol", "simple-json");
            final var environment = new HashMap<>(object(fields.getOrDefault("environment", Map.of())));
            environment.putIfAbsent("inherit", List.of());
            environment.putIfAbsent("set", Map.of());
            fields.put("environment", environment);
            result.add(mapper.fromString(CustomToolConfiguration.class, mapper.toString(fields)));
        }
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object value) {
        require(value instanceof Map<?, ?>);
        return (Map<String, Object>) value;
    }

    private String runtimeRevision(final BestieConfigurationService.Resolved resolved) {
        final var runtime = new HashMap<>(resolved.effective());
        runtime.remove("bestie");
        return BestieConfigurationFingerprint.digest(mapper, runtime);
    }

    private void checkHttpsConfiguration(final BestieConfigurationService.Resolved resolved) {
        require(httpsLimits.equals(resolved.settings().execution().https()));

        final var http = resolved.effective().get("httpClient");
        final var certificates = http == null ? null : object(http).get("certificates");
        final var startup =
                runtime.httpClient() == null ? null : runtime.httpClient().certificates();
        require(normalizeCertificates(startup).equals(readCertificates(certificates)));
    }

    private HttpClientCertificateConfiguration readCertificates(final Object certificates) {
        if (certificates == null) {
            return DEFAULT_CERTIFICATES;
        }
        final var fields = new HashMap<>(object(certificates));
        fields.putIfAbsent("importGlobalCertificate", true);
        fields.putIfAbsent("custom", List.of());
        return mapper.fromString(HttpClientCertificateConfiguration.class, mapper.toString(fields));
    }

    private static HttpClientCertificateConfiguration normalizeCertificates(
            final HttpClientCertificateConfiguration configuration) {
        if (configuration == null) {
            return DEFAULT_CERTIFICATES;
        }
        return configuration.custom() == null
                ? new HttpClientCertificateConfiguration(configuration.importGlobalCertificate(), List.of())
                : configuration;
    }

    private static void require(final boolean condition) {
        if (!condition) {
            throw new SecurityException("Custom tool unavailable or revoked");
        }
    }
}
