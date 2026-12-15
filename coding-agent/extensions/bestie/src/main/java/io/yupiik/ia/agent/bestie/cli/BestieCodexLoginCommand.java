/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.bestie.bootstrap.BestieInvocationPolicy;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import io.yupiik.ia.agent.core.llm.CodexLoginService;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Explicit one-shot login; never enables the automatic login dispatcher. */
@DefaultScoped
@Command(
        name = {"bestie", "codex", "login"},
        description = "Authorize an existing Codex provider in your browser and save the login in the Bestie profile.")
public class BestieCodexLoginCommand implements Runnable {
    private static final List<String> COMMAND = List.of("bestie", "codex", "login");

    private final Conf options;
    private final Args invocation;
    private final BestieInvocationPolicy policy;
    private final ProviderManager providers;
    private final CodexLoginService login;
    private final ExecutorService executor;
    private final Stderr stderr;

    public BestieCodexLoginCommand(
            final Conf options,
            final Args invocation,
            final BestieInvocationPolicy policy,
            final ProviderManager providers,
            final CodexLoginService login,
            final ExecutorService executor,
            final Stderr stderr) {
        this.options = options;
        this.invocation = invocation;
        this.policy = policy;
        this.providers = providers;
        this.login = login;
        this.executor = executor;
        this.stderr = stderr;
    }

    @Override
    public void run() {
        run(System.console() != null);
    }

    void run(final boolean terminal) {
        final var args = invocation.args();
        if (args.size() < COMMAND.size() || !COMMAND.equals(args.subList(0, COMMAND.size())) || !policy.interactive()) {
            throw new IllegalStateException("Codex login requires an explicit interactive Bestie login command.");
        }
        if (!terminal) {
            throw new IllegalStateException("Bestie Codex login requires a terminal.");
        }
        final var request = new CodexLoginService.LoginRequest(options.provider(), false, false, null);
        // ProviderManager.provider(id) falls back to the default on a typo. Never do that for login.
        final var matching = providers.providers().stream()
                .filter(p -> request.provider().equals(p.id())
                        || ("default".equals(request.provider()) && (p.id() == null || p.id().isBlank())))
                .toList();
        if (matching.size() != 1
                || ChatRoutes.taskFlavor(
                                matching.getFirst().api(), matching.getFirst().baseUrl())
                        != ApiFlavor.CODEX) {
            throw new IllegalArgumentException("Select an existing, unambiguous Codex provider with --provider.");
        }

        // The injected service uses the same constrained storageHome as Bestie's request auth helper.
        try (final var attempt = login.newAttempt(request, new CodexLoginService.LoginListener() {
            @Override
            public void browser(final String url) {
                final var stream = stderr.stream();
                stream.println("Authorize Codex in your browser:\n" + url);
                if (stream.checkError()) {
                    throw new IllegalStateException("Authentication instruction delivery failed.");
                }
            }
        })) {
            final var hook = new Thread(() -> cancelAndDrain(attempt), "bestie-codex-login-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                attempt.start(executor);
                attempt.drained().toCompletableFuture().get();
                final var result = attempt.completion().toCompletableFuture().get();
                if (result.state() != CodexLoginService.LoginState.SUCCEEDED || !result.credentialsCommitted()) {
                    throw new IllegalStateException("Bestie Codex login failed or was cancelled.");
                }
                stderr.stream().println("Codex login saved in the Bestie profile.");
            } catch (final InterruptedException interrupted) {
                cancelAndDrain(attempt);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Bestie Codex login was interrupted.");
            } catch (final ExecutionException failure) {
                throw new IllegalStateException("Bestie Codex login failed.");
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (final IllegalStateException ignored) {
                    // Process shutdown already owns the hook.
                }
            }
        }
    }

    private static void cancelAndDrain(final CodexLoginService.LoginAttempt attempt) {
        attempt.cancel();
        try {
            attempt.drained().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException ignored) {
            // Bounded shutdown; neither the HTTP client nor the executor belongs to this command.
        }
    }

    @RootConfiguration("bestie.codex.login")
    public record Conf(
            @Property(required = true, documentation = "Exact configured Codex provider ID.")
            String provider) {}
}
