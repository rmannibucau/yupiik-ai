/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.http.HttpMatcher;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.framework.build.api.metadata.BeanMetadata;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.parser.BufferProvider;
import io.yupiik.fusion.json.internal.parser.JsonParser;
import io.yupiik.fusion.json.spi.Parser;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundCommand;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundProjects;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundRoutes;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * Install BEFORE the broad BestieManagementEndpoints prefix matcher, inside BestieWebSecurity and
 * the existing exact Host/Origin WebEndpointDispatcher. Never installs YCA RPC/session/SSE handlers.
 * POST /api/bestie/foreground/send starts a turn; POST .../resume sends a turn to a bridge-owned
 * session. POST .../receipt inspects only and never resolves a runtime or claims dispatch.
 * POST .../btw and .../btw-cancel target an already active attachment, never a competing runtime.
 * POST .../feedback accepts only requestId; .../feedback-answer additionally requires challengeId
 * and answer (Confirm/Cancel). These model-free operations are bound to the sending capability.
 * Turn operations use the same stable-ID receipt space and CLI Conf fields plus requestId.
 * Nullable CLI arguments must be present as JSON null. No GET/mount operation opens a conversation.
 * GET .../projects exposes the owner-configured project catalog and model-free picker metadata.
 */
@ApplicationScoped
public class BestieForegroundEndpoints {
    public static final String ENDPOINT_GROUP_KEY = "bestie.http.group";
    public static final String ENDPOINT_GROUP = "foreground";
    private static final String PREFIX = "/api/bestie/foreground/";
    private static final int MAX_BODY = 65536;
    private static final Set<String> FIELDS = Set.of(
            "requestId",
            "prompt",
            "send",
            "resume",
            "project",
            "workingDir",
            "provider",
            "model",
            "remember",
            "profile");
    private final BestieForegroundChat chat;
    private final BiPredicate<String, String> permits;
    private final BestieWebSecurity security;
    private final JsonMapper mapper;
    private final Supplier<Map<String, Object>> projects;

    /** Proxy construction only; all real instances go through a validated constructor. */
    protected BestieForegroundEndpoints() {
        chat = null;
        permits = null;
        security = null;
        mapper = null;
        projects = null;
    }

    /** Installing the endpoint is model-free; runtime lookup follows durable human admission. */
    public BestieForegroundEndpoints(
            final BestieJournal journal,
            final BestieAccessCapabilities capabilities,
            final RuntimeContainer container,
            final JsonMapper mapper) {
        this(
                new BestieForegroundChat(
                        new BestieForegroundReceipts(Objects.requireNonNull(journal), Objects.requireNonNull(mapper)),
                        runtimeLookup(Objects.requireNonNull(container))),
                capabilities::permits,
                mapper,
                () -> projects(container));
    }

    private static Map<String, Object> projects(final RuntimeContainer container) {
        try (final var configuration = container.lookup(BestieConfigurationService.class);
                final var runtime = container.lookup(CodingAgentConfiguration.class);
                final var providers = container.lookup(ProviderManager.class)) {
            final var resolved = configuration.instance().resolve();
            final var foreground = resolved.settings().foreground();
            final var result = new HashMap<String, Object>();
            final String policyId;
            if (foreground == null) {
                result.put("mode", "legacy");
                final var learning = resolved.settings().learning();
                final var source = learning != null && Boolean.TRUE.equals(learning.enabled())
                        ? learning.sources().get("foreground")
                        : null;
                policyId = source == null ? null : source.dataPolicy();
            } else {
                final var catalog = BestieForegroundProjects.catalog(resolved);
                result.put("mode", "catalog");
                result.put(
                        "projects",
                        catalog.projects().stream()
                                .map(project -> Map.of(
                                        "id",
                                        project.id(),
                                        "path",
                                        project.path().toString()))
                                .toList());
                result.put("defaultProject", catalog.defaultProject());
                result.put("allowCustomProjectDir", catalog.allowCustomProjectDir());
                if (catalog.defaultProject() != null) {
                    result.put("defaultWorkingDir", ".");
                }
                policyId = foreground.dataPolicy();
            }
            result.put("personas", BestieForegroundRoutes.personas(runtime.instance()));
            final var policy =
                    policyId == null ? null : resolved.settings().dataPolicies().get(policyId);
            addRoutes(
                    result,
                    runtime.instance(),
                    providers.instance(),
                    policy == null ? List.of() : policy.allowedModelRefs());
            return result;
        }
    }

    private static void addRoutes(
            final Map<String, Object> metadata,
            final CodingAgentConfiguration runtime,
            final ProviderManager providers,
            final List<String> allowedRefs) {
        final var suggestions = new ArrayList<Map<String, Object>>();
        final var defaultId = runtime.provider().resolvedDefaultProvider();
        final var seen = new HashSet<String>();
        // Use the same first configured entry for an exact ID as foreground admission does.
        for (final var provider : providers.providers().stream()
                .filter(p -> p.id() != null && !p.id().isBlank())
                .sorted(Comparator.comparing(ProviderConfiguration::id))
                .toList()) {
            if (!seen.add(provider.id())) {
                continue;
            }
            final var prefix = "$" + provider.id() + "/";
            final var models = allowedRefs.stream()
                    .filter(ref -> ref.startsWith(prefix))
                    .map(ref -> ref.substring(prefix.length()))
                    .filter(model -> !model.isBlank() && !model.startsWith("$"))
                    .distinct()
                    .sorted()
                    .toList();
            if (!models.isEmpty()) {
                suggestions.add(Map.of("id", provider.id(), "models", models));
            }
            if (provider.id().equals(defaultId) && provider.model() != null && models.contains(provider.model())) {
                metadata.put("defaultProvider", provider.id());
                metadata.put("defaultModel", provider.model());
            }
        }
        metadata.put("providers", suggestions);
    }

    private static Supplier<BestieForegroundChat.Runtime> runtimeLookup(final RuntimeContainer container) {
        return () -> {
            final var frontend = container.lookup(BestieForegroundFrontend.class);
            try {
                final var entry = container.lookup(BestieForegroundCommand.EntryAuthority.class);
                return new BestieForegroundChat.Runtime(frontend.instance(), entry.instance(), () -> {
                    try {
                        entry.close();
                    } finally {
                        frontend.close();
                    }
                });
            } catch (final RuntimeException | Error failure) {
                frontend.close();
                throw failure;
            }
        };
    }

    /** Explicit embedding with a caller-selected receipt/runtime authority. */
    public static BestieForegroundEndpoints embedded(
            final BestieForegroundChat chat, final BestieAccessCapabilities capabilities, final JsonMapper mapper) {
        return new BestieForegroundEndpoints(
                chat,
                capabilities::permits,
                mapper,
                () -> Map.of("mode", "legacy", "providers", List.of(), "personas", List.of()));
    }

    private BestieForegroundEndpoints(
            final BestieForegroundChat chat,
            final BiPredicate<String, String> permits,
            final JsonMapper mapper,
            final Supplier<Map<String, Object>> projects) {
        this.mapper = Objects.requireNonNull(mapper);
        this.chat = Objects.requireNonNull(chat);
        this.permits = Objects.requireNonNull(permits);
        this.projects = Objects.requireNonNull(projects);
        security = new BestieWebSecurity(null, List.of(), mapper);
    }

    public Endpoint forListener(final BiPredicate<String, String> authority) {
        final var delegate = new BestieForegroundEndpoints(chat, authority, mapper, projects);
        return Endpoint.of(request -> request.path().startsWith(PREFIX), delegate::handle);
    }

    @HttpMatcher(path = PREFIX, pathMatching = HttpMatcher.PathMatching.STARTS_WITH)
    @BeanMetadata(name = ENDPOINT_GROUP_KEY, value = ENDPOINT_GROUP)
    public CompletionStage<Response> handle(final Request request) {
        final var denied = security.rejectManagement(request, permits);
        if (denied != null) {
            return completedFuture(denied);
        }
        if (request.query() != null && !request.query().isEmpty()) {
            return completedFuture(error(400, "query-not-supported"));
        }
        if ((PREFIX + "projects").equals(request.path())) {
            if (!"GET".equals(request.method())) {
                return completedFuture(error(405, "explicit-get-required"));
            }
            try {
                final var catalog = projects.get();
                return completedFuture(
                        permits.test(request.header("authorization"), "manage")
                                ? response(200, catalog)
                                : error(401, "unauthorized"));
            } catch (final RuntimeException unavailable) {
                return completedFuture(error(503, "project-catalog-unavailable"));
            }
        }
        if (!Set.of(
                        PREFIX + "send",
                        PREFIX + "resume",
                        PREFIX + "receipt",
                        PREFIX + "btw",
                        PREFIX + "btw-cancel",
                        PREFIX + "feedback",
                        PREFIX + "feedback-answer")
                .contains(request.path())) {
            return completedFuture(error(404, "not-found"));
        }
        if (!"POST".equals(request.method())) {
            return completedFuture(error(405, "explicit-post-required"));
        }
        final var authorization = request.header("authorization");
        if (!permits.test(authorization, "manage")) {
            return completedFuture(error(401, "unauthorized"));
        }
        if (Long.parseLong(request.header("content-length")) > MAX_BODY) {
            return completedFuture(error(413, "request-too-large"));
        }
        return body(request)
                .thenApply(text -> {
                    // Do not trust authentication performed before a delayed request body.
                    if (!permits.test(authorization, "manage")) {
                        return error(401, "unauthorized");
                    }
                    final var owner = ownerBinding(authorization);
                    if (request.path().equals(PREFIX + "feedback")
                            || request.path().equals(PREFIX + "feedback-answer")) {
                        final var answering = request.path().equals(PREFIX + "feedback-answer");
                        final var data = feedbackInput(text, answering);
                        if (!answering) {
                            return response(200, chat.feedback(data.get("requestId"), owner));
                        }
                        final var accepted =
                                chat.answer(data.get("requestId"), owner, data.get("challengeId"), data.get("answer"));
                        return response(accepted ? 200 : 409, Map.of("status", accepted ? "accepted" : "unavailable"));
                    }
                    validate(text);
                    final var data = mapper.fromString(Input.class, text);
                    if (!Boolean.TRUE.equals(data.send())) {
                        throw new IllegalArgumentException("Explicit send and CLI arguments required");
                    }
                    final var resume = data.resume();
                    final var inspection = request.path().equals(PREFIX + "receipt");
                    final var btw = request.path().equals(PREFIX + "btw")
                            || request.path().equals(PREFIX + "btw-cancel");
                    if (btw
                            && (resume == null
                                    || resume.isBlank()
                                    || data.remember() != null
                                    || data.prompt() == null
                                    || (request.path().equals(PREFIX + "btw-cancel")
                                            ? !data.prompt().equals("/btw-cancel")
                                            : !data.prompt().startsWith("/btw ")))) {
                        throw new IllegalArgumentException("Explicit BTW request and active target required");
                    }
                    if (!inspection
                            && !btw
                            && (request.path().equals(PREFIX + "resume")
                                    ? resume == null || resume.isBlank()
                                    : resume != null)) {
                        throw new IllegalArgumentException("Invalid resume selection");
                    }
                    final var input = new BestieForegroundCommand.Conf(
                            data.prompt(),
                            true,
                            resume,
                            data.project(),
                            data.workingDir(),
                            data.provider(),
                            data.model(),
                            data.remember(),
                            data.profile());
                    final var requestId = data.requestId();
                    final var result = inspection
                            ? chat.inspect(requestId, input)
                            : chat.send(requestId, input, owner, () -> permits.test(authorization, "manage"));
                    return response("rejected".equals(result.status()) ? 400 : 200, result.jsonValue());
                })
                .exceptionally(this::failure);
    }

    @JsonModel
    public record Input(
            String requestId,
            String prompt,
            Boolean send,
            String resume,
            String project,
            String workingDir,
            String provider,
            String model,
            String remember,
            String profile) {}

    private String ownerBinding(final String authorization) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(authorization.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Map<String, String> feedbackInput(final String text, final boolean answering) {
        final var expected = answering ? Set.of("requestId", "challengeId", "answer") : Set.of("requestId");
        final var values = new HashMap<String, String>();
        try (final var parser = new JsonParser(new StringReader(text), 8192, new BufferProvider(8192, 2), true)) {
            parser.enforceNext(Parser.Event.START_OBJECT);
            while (parser.hasNext()) {
                final var event = parser.next();
                if (event == Parser.Event.END_OBJECT) {
                    if (parser.hasNext()
                            || !values.keySet().equals(expected)
                            || (answering && !Set.of("Confirm", "Cancel").contains(values.get("answer")))) {
                        throw new IllegalArgumentException("Invalid feedback envelope");
                    }
                    return Map.copyOf(values);
                }
                if (event != Parser.Event.KEY_NAME) {
                    throw new IllegalArgumentException("Flat feedback envelope required");
                }
                final var key = parser.getString();
                if (!expected.contains(key) || values.containsKey(key)) {
                    throw new IllegalArgumentException("Unknown or duplicate feedback field");
                }
                parser.enforceNext(Parser.Event.VALUE_STRING);
                final var value = parser.getString();
                if (value.isBlank() || value.length() > 128) {
                    throw new IllegalArgumentException("Feedback field exceeds bound");
                }
                values.put(key, value);
            }
            throw new IllegalArgumentException("Incomplete feedback envelope");
        } catch (final RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid feedback JSON", invalid);
        }
    }

    private void validate(final String text) {
        // Validate the command envelope before the generated codec decodes it.
        // ConfigurationDocument intentionally rejects null, whereas optional CLI arguments need it.
        try (final var parser = new JsonParser(new StringReader(text), 8192, new BufferProvider(8192, 2), true)) {
            parser.enforceNext(Parser.Event.START_OBJECT);
            final var fields = new HashSet<String>();
            while (parser.hasNext()) {
                final var event = parser.next();
                if (event == Parser.Event.END_OBJECT) {
                    if (parser.hasNext()) {
                        throw new IllegalArgumentException("Trailing JSON");
                    }
                    if (!(fields.equals(FIELDS)
                            || (fields.size() == FIELDS.size() - 1
                                    && !fields.contains("profile")
                                    && FIELDS.containsAll(fields)))) {
                        throw new IllegalArgumentException("Explicit CLI arguments required");
                    }
                    return;
                }
                if (event != Parser.Event.KEY_NAME) {
                    throw new IllegalArgumentException("Flat command required");
                }
                final var key = parser.getString();
                if (!FIELDS.contains(key) || !fields.add(key)) {
                    throw new IllegalArgumentException("Unknown or duplicate argument");
                }
                final var value = parser.next();
                final var valid = key.equals("send")
                        ? value == Parser.Event.VALUE_TRUE || value == Parser.Event.VALUE_FALSE
                        : value == Parser.Event.VALUE_STRING
                                || value == Parser.Event.VALUE_NULL
                                        && !key.equals("requestId")
                                        && !key.equals("prompt");
                if (!valid) {
                    throw new IllegalArgumentException("Invalid CLI argument type");
                }
            }
            throw new IllegalArgumentException("Incomplete command");
        } catch (final RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid foreground JSON", invalid);
        }
    }

    private CompletableFuture<String> body(final Request request) {
        return boundedBody(request, MAX_BODY);
    }

    static CompletableFuture<String> boundedBody(final Request request, final int limit) {
        final var result = new CompletableFuture<String>();
        final var subscription = new AtomicReference<Flow.Subscription>();
        result.orTimeout(5, TimeUnit.SECONDS).whenComplete((value, failure) -> {
            if (failure != null && subscription.get() != null) {
                subscription.get().cancel();
            }
        });
        request.body().subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override
            public void onSubscribe(final Flow.Subscription value) {
                if (!subscription.compareAndSet(null, value) || result.isDone()) {
                    value.cancel();
                } else {
                    value.request(1);
                }
            }

            @Override
            public void onNext(final ByteBuffer value) {
                if (result.isDone()) {
                    return;
                }
                if (value.remaining() > limit - bytes.size()) {
                    result.completeExceptionally(new IllegalArgumentException("Request too large"));
                    return;
                }
                final var chunk = new byte[value.remaining()];
                value.get(chunk);
                bytes.writeBytes(chunk);
                subscription.get().request(1);
            }

            @Override
            public void onError(final Throwable failure) {
                result.completeExceptionally(failure);
            }

            @Override
            public void onComplete() {
                try {
                    final var decoder = StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT);
                    result.complete(
                            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString());
                } catch (final CharacterCodingException invalid) {
                    result.completeExceptionally(new IllegalArgumentException("Invalid UTF-8"));
                }
            }
        });
        return result;
    }

    private Response failure(final Throwable cause) {
        Throwable failure = cause;
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof BestieForegroundReceipts.InputMismatchException) {
            return error(409, "request-input-mismatch");
        }
        if (failure instanceof IllegalArgumentException) {
            return error(400, "invalid-foreground-request");
        }
        // No raw setup/provider/parser errors or credentials in HTTP responses.
        return error(503, "status-unknown-retry-identical-id-and-input-only");
    }

    private Response error(final int status, final String code) {
        return response(status, Map.of("error", code));
    }

    private Response response(final int status, final Map<String, Object> value) {
        return Response.of()
                .status(status)
                .header("content-type", "application/json")
                .header("cache-control", "private, no-store")
                .header("pragma", "no-cache")
                .header("x-content-type-options", "nosniff")
                .header("referrer-policy", "no-referrer")
                .body(mapper.toString(value))
                .build();
    }
}
