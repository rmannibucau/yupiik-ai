/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.parse;
import static io.yupiik.ia.agent.bestie.web.BestieForegroundEndpoints.boundedBody;
import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieManagementChatConfiguration;
import io.yupiik.ia.agent.bestie.management.BestieChatTools;
import io.yupiik.ia.agent.bestie.report.ReportHttpService;
import io.yupiik.ia.agent.bestie.report.ReportService;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.RetryMode;
import io.yupiik.ia.agent.core.llm.Tool;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Account-session route; deliberately not installed for legacy management capabilities or standalone pairing. */
public final class BestieManagementChatEndpoints {
    private static final String PATH = "/api/bestie/management-chat";
    private static final String CONFIRM = PATH + "/confirm";
    private static final String CLEAR = PATH + "/clear";
    private static final int MAX_BODY = 24 * 1024;
    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern CHAT_ID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private final JsonMapper mapper;
    private final BestieWebSecurity security;
    private final BestieManagementChat chat;
    private final BiPredicate<String, String> permits;
    private final Supplier<Policy> policy;

    public static Endpoint forListener(
            final JsonMapper mapper,
            final BiPredicate<String, String> permits,
            final BestieConfigurationService configuration,
            final RuntimeContainer container,
            final BestieManagement management,
            final BestieManagement.Owner owner,
            final ReportService reports,
            final Function<String, ReportHttpService.Location> locations) {
        final var domain = new BestieChatTools(management, owner);
        final var operations = new BestieManagementChat.Operations() {
            @Override
            public List<Tool> definitions(final boolean admin) {
                final var definitions = BestieChatTools.definitions(admin);
                if (!admin) {
                    return definitions.stream()
                            .filter(tool -> tool.function().name().equals("bestie_reports"))
                            .toList();
                }
                final var extended = new ArrayList<>(definitions);
                extended.add(Tool.function(
                        "bestie_latest_report",
                        "Find the latest published report by producing run admission for an exact task ID. Compare its run ID with bestie_latest_run before saying it is from the latest run.",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("taskId", Map.of("type", "string")),
                                "required",
                                List.of("taskId"),
                                "additionalProperties",
                                false)));
                return List.copyOf(extended);
            }

            @Override
            public BestieManagementChat.ToolResult call(
                    final String name, final Map<String, Object> args, final boolean admin) {
                if (!admin) {
                    // Report accounts get precisely the published browser index, not the owner's management view.
                    if (!"bestie_reports".equals(name)
                            || !Set.of("reportId").containsAll(args.keySet())
                            || (!args.isEmpty() && !(args.get("reportId") instanceof String))) {
                        return new BestieManagementChat.ToolResult(Map.of("status", "forbidden"), List.of(), null);
                    }
                    final var index = reports.browserIndex().stream()
                            .filter(report ->
                                    args.isEmpty() || report.reportId().equals(args.get("reportId")))
                            .limit(12)
                            .toList();
                    final var items = index.stream()
                            .map(report -> Map.of(
                                    "id",
                                    report.reportId(),
                                    "status",
                                    report.status(),
                                    "publishedAt",
                                    report.publishedAt(),
                                    "expiresAt",
                                    report.expiresAt()))
                            .toList();
                    final var links = index.stream()
                            .limit(6)
                            .map(report -> locations.apply(report.reportId()))
                            .filter(location -> location != null
                                    && "ready".equals(location.servingStatus())
                                    && location.viewerUrl() != null)
                            .map(location ->
                                    Map.of("label", "Open report " + location.reportId(), "url", location.viewerUrl()))
                            .toList();
                    return new BestieManagementChat.ToolResult(
                            Map.of("status", "available", "items", items), links, null);
                }
                if ("bestie_latest_report".equals(name)) {
                    if (args.size() != 1
                            || !(args.get("taskId") instanceof String taskId)
                            || !TASK_ID.matcher(taskId).matches()) {
                        throw new IllegalArgumentException();
                    }
                    final var latest = reports.latestPublishedForTask(taskId);
                    if (latest == null) {
                        return new BestieManagementChat.ToolResult(Map.of("status", "not-found"), List.of(), null);
                    }
                    final var result = domain.call("bestie_reports", Map.of("reportId", latest.reportId()), true);
                    return new BestieManagementChat.ToolResult(
                            result.data(),
                            result.links().stream()
                                    .map(link -> Map.of("label", link.label(), "url", link.url()))
                                    .toList(),
                            null);
                }
                final var result = domain.call(name, args, true);
                final var candidate = result.proposal();
                final var proposal = candidate == null
                        ? null
                        : new BestieManagementChat.Proposal() {
                            @Override
                            public String label() {
                                return candidate.summary();
                            }

                            @Override
                            public String description() {
                                return "Bestie will recheck the target before submitting this action.";
                            }

                            @Override
                            public String confirm(final BooleanSupplier authorized) {
                                return domain.confirm(candidate, authorized);
                            }
                        };
                return new BestieManagementChat.ToolResult(
                        result.data(),
                        result.links().stream()
                                .map(link -> Map.of("label", link.label(), "url", link.url()))
                                .toList(),
                        proposal);
            }
        };
        final var chat = new BestieManagementChat(mapper, operations, (route, messages, tools, cancelled) -> {
            try (final var borrowed = container.lookup(ChatClient.class)) {
                final var client = borrowed.instance();
                final var provider = client.provider(route);
                if (provider == null || !route.providerId().equals(client.providerId(route))) {
                    throw new IOException("Exact chat provider unavailable");
                }
                return client.chat(
                                new ChatCompletionRequest(
                                                null, messages, null, null, false, tools, "auto", 1_024, null, null,
                                                null, route)
                                        .withRetryMode(RetryMode.COOPERATIVE),
                                cancelled)
                        .message();
            }
        });
        return new BestieManagementChatEndpoints(mapper, chat, permits, () -> {
                    final var settings = BestieManagementChatConfiguration.from(
                            object(configuration.resolve().effective().get("bestie")));
                    final var modelRef = settings.modelRef();
                    final var separator = modelRef == null ? -1 : modelRef.indexOf('/');
                    return new Policy(
                            settings.allows(true, true),
                            !settings.allows(true, false),
                            modelRef == null
                                    ? null
                                    : new ChatSettings(
                                            modelRef.substring(1, separator),
                                            modelRef.substring(separator + 1),
                                            null,
                                            null));
                })
                .endpoint();
    }

    BestieManagementChatEndpoints(
            final JsonMapper mapper,
            final BestieManagementChat chat,
            final BiPredicate<String, String> permits,
            final Supplier<Policy> policy) {
        this.mapper = mapper;
        this.chat = chat;
        this.permits = permits;
        this.policy = policy;
        this.security = new BestieWebSecurity(null, List.of(), mapper);
    }

    static boolean matches(final Request request) {
        return Set.of(PATH, CONFIRM, CLEAR).contains(request.path());
    }

    Endpoint endpoint() {
        return Endpoint.of(BestieManagementChatEndpoints::matches, this::handle);
    }

    private CompletionStage<Response> handle(final Request request) {
        final var checked =
                security.rejectManagement(request, (token, operation) -> permits.test(token, "reports.read"));
        if (checked != null) {
            return completedFuture(checked);
        }
        if (request.query() != null && !request.query().isEmpty()) {
            return completedFuture(error(400, "query-not-supported"));
        }
        final var authorization = request.header("authorization");
        final var access = access(authorization);
        if ("GET".equals(request.method()) && PATH.equals(request.path())) {
            return completedFuture(response(
                    200,
                    access == null
                            ? Map.of("available", false)
                            : Map.of(
                                    "available",
                                    true,
                                    "provider",
                                    access.route().providerId(),
                                    "model",
                                    access.route().model(),
                                    "actions",
                                    access.admin())));
        }
        if (!"POST".equals(request.method())) {
            return completedFuture(error(405, "method-not-allowed"));
        }
        if (access == null) {
            return completedFuture(error(403, "management-chat-unavailable"));
        }
        if (Long.parseLong(request.header("content-length")) > MAX_BODY) {
            return completedFuture(error(413, "request-too-large"));
        }
        return boundedBody(request, MAX_BODY)
                .handleAsync(
                        (text, failure) -> {
                            try {
                                if (failure != null) {
                                    return error(400, "invalid-request-body");
                                }
                                if (!access.current().getAsBoolean()) {
                                    return error(403, "management-chat-unavailable");
                                }
                                final var input = parse(mapper, text);
                                if (CONFIRM.equals(request.path())) {
                                    validateKeys(input, Set.of("conversationId", "proposalId"));
                                    return response(
                                            200,
                                            chat.confirm(
                                                    access,
                                                    id(input, "conversationId", true),
                                                    id(input, "proposalId", true)));
                                }
                                if (CLEAR.equals(request.path())) {
                                    validateKeys(input, Set.of("conversationId"));
                                    chat.clear(access, id(input, "conversationId", true));
                                    return response(200, Map.of("status", "cleared"));
                                }
                                validateKeys(input, Set.of("message", "conversationId"));
                                if (!(input.get("message") instanceof String message)) {
                                    throw new IllegalArgumentException();
                                }
                                return response(
                                        200, chat.send(access, id(input, "conversationId", false), message.strip()));
                            } catch (final IllegalArgumentException invalid) {
                                return error(400, "invalid-chat-request");
                            } catch (final SecurityException denied) {
                                return error(403, "management-chat-unavailable");
                            } catch (final BestieManagementChat.Missing missing) {
                                return error(404, "chat-or-proposal-unavailable");
                            } catch (final BestieManagementChat.Busy busy) {
                                return error(409, "chat-busy");
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return error(503, "management-chat-interrupted");
                            } catch (final IOException | RuntimeException unavailable) {
                                return error(503, "management-chat-provider-or-data-unavailable");
                            }
                        },
                        command -> Thread.startVirtualThread(command));
    }

    private BestieManagementChat.Access access(final String token) {
        if (!permits.test(token, "reports.read")) {
            return null;
        }
        final var selected = policy.get();
        final var admin = permits.test(token, "manage");
        if (selected == null || !selected.allows(admin)) {
            return null;
        }
        return new BestieManagementChat.Access(
                binding(token),
                admin,
                selected.route(),
                () -> permits.test(token, "reports.read")
                        && admin == permits.test(token, "manage")
                        && selected.equals(policy.get()));
    }

    private static String binding(final String token) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void validateKeys(final Map<String, Object> input, final Set<String> keys) {
        if (!keys.containsAll(input.keySet())) {
            throw new IllegalArgumentException();
        }
    }

    private static String id(final Map<String, Object> input, final String key, final boolean required) {
        if (input.get(key) instanceof String value && CHAT_ID.matcher(value).matches()) {
            return value;
        }
        if (required || input.containsKey(key)) {
            throw new IllegalArgumentException();
        }
        return null;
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

    record Policy(boolean enabled, boolean adminOnly, ChatSettings route) {
        boolean allows(final boolean admin) {
            return enabled
                    && (!adminOnly || admin)
                    && route != null
                    && route.providerId() != null
                    && route.model() != null
                    && !route.model().startsWith("$");
        }
    }
}
