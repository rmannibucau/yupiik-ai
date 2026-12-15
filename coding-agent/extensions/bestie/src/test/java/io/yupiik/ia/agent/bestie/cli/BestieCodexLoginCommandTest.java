/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.bestie.bootstrap.BestieInvocationPolicy;
import io.yupiik.ia.agent.core.configuration.InteractiveLoginConfiguration;
import io.yupiik.ia.agent.core.io.Stderr;
import io.yupiik.ia.agent.core.llm.CodexAuthTemplateHelper;
import io.yupiik.ia.agent.core.llm.CodexLoginService;
import io.yupiik.ia.agent.core.llm.CodexLoginService.LoginRequest;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.codex.CodexNotAuthenticatedException;
import io.yupiik.llm.client.codex.model.CodexTokenStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieCodexLoginCommandTest {
    private static final String PROVIDER = "overlay-codex";
    private static final List<String> LOGIN = List.of("bestie", "codex", "login", "--provider", PROVIDER);

    @TempDir
    Path root;

    @Test
    void discoversBrowserLoginAndDocumentsTheShortOption() throws Exception {
        try (final var container = container(List.of("bestie", "codex", "login", "--help"));
                final var awaiter = container.lookup(CliAwaiter.class)) {
            final var help = assertThrows(
                    IllegalArgumentException.class, () -> awaiter.instance().await());
            assertTrue(help.getMessage().contains("bestie/codex/login"), help::getMessage);
            assertTrue(help.getMessage().contains("--provider"), help::getMessage);
            assertFalse(Files.exists(root.resolve("bestie-home/providers")));
        }
    }

    @Test
    void bindsProviderFromTheDocumentedInvocationBeforeRejectingUnattendedLogin() throws Exception {
        final var args = new ArrayList<>(LOGIN);
        args.addAll(List.of("--interactive", "false"));
        try (final var container = container(args);
                final var awaiter = container.lookup(CliAwaiter.class)) {
            final var failure = assertThrows(
                    IllegalStateException.class, () -> awaiter.instance().await());
            assertEquals("Codex login requires an explicit interactive Bestie login command.", failure.getMessage());
            assertFalse(Files.exists(root.resolve("bestie-home/providers")));
        }
    }

    @Test
    void onlyAnInteractiveLoginInvocationCanStartABrowserAttemptForAnExactCodexProvider() throws Exception {
        try (final var container = container(LOGIN);
                final var providers = container.lookup(ProviderManager.class);
                final var executor = Executors.newSingleThreadExecutor();
                final var output = new PrintStream(new ByteArrayOutputStream())) {
            executor.shutdown(); // Reject task submission: never start OAuth or bind the callback listener.
            final var requests = new ArrayList<LoginRequest>();
            final var login = new CodexLoginService(null, null, null) {
                @Override
                public LoginAttempt newAttempt(final LoginRequest request, final LoginListener listener) {
                    requests.add(request);
                    return super.newAttempt(request, listener);
                }
            };
            final var stderr = new Stderr(output);
            for (final var args : List.of(
                    List.of("bestie", "serve", "--interactive", "true"),
                    List.of("bestie", "worker", "--interactive", "true"),
                    List.of("bestie", "codex", "login", "--interactive", "false"))) {
                assertThrows(
                        IllegalStateException.class,
                        () -> new BestieCodexLoginCommand(
                                        new BestieCodexLoginCommand.Conf(PROVIDER),
                                        new Args(args),
                                        BestieInvocationPolicy.resolve(args),
                                        providers.instance(),
                                        login,
                                        executor,
                                        stderr)
                                .run(true));
            }
            final var command = new BestieCodexLoginCommand(
                    new BestieCodexLoginCommand.Conf(PROVIDER),
                    new Args(LOGIN),
                    BestieInvocationPolicy.resolve(LOGIN),
                    providers.instance(),
                    login,
                    executor,
                    stderr);
            assertThrows(IllegalStateException.class, () -> command.run(false));
            for (final var invalid : List.of("missing", "plain", "../escaped")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new BestieCodexLoginCommand(
                                        new BestieCodexLoginCommand.Conf(invalid),
                                        new Args(LOGIN),
                                        BestieInvocationPolicy.resolve(LOGIN),
                                        providers.instance(),
                                        login,
                                        executor,
                                        stderr)
                                .run(true));
            }
            assertTrue(requests.isEmpty());
            final var failure = assertThrows(IllegalStateException.class, () -> command.run(true));
            assertEquals("Bestie Codex login failed or was cancelled.", failure.getMessage());
            assertEquals(List.of(new LoginRequest(PROVIDER, false, false, null)), requests);
            assertFalse(Files.exists(root.resolve("bestie-home/providers")));
        }
    }

    @Test
    void loginStoreAndRuntimeAuthShareOnlyTheBestieProfileWithoutEnablingInteractiveLogin() throws Exception {
        try (final var container = container(LOGIN);
                final var policy = container.lookup(InteractiveLoginConfiguration.class);
                final var login = container.lookup(CodexLoginService.class);
                final var auth = container.lookup(CodexAuthTemplateHelper.class)) {
            assertFalse(policy.instance().enabled());
            assertThrows(
                    CodexNotAuthenticatedException.class, () -> auth.instance().resolveCredentials(PROVIDER));
            final var fixture = new CodexTokenStore("fixture-access", null, "fixture-account", Long.MAX_VALUE, null);
            login.instance().save(PROVIDER, fixture);
            assertTrue(Files.isRegularFile(root.resolve("bestie-home/providers/" + PROVIDER + "/codex.auth.json")));
            assertFalse(Files.exists(root.resolve("ordinary/providers")));
            assertEquals(
                    fixture.accessToken(),
                    auth.instance().resolveCredentials(PROVIDER).accessToken());
        }
    }

    private RuntimeContainer container(final List<String> command) throws Exception {
        final var base = root.resolve("base.json");
        final var home = Files.createDirectories(root.resolve("bestie-home"));
        Files.writeString(base, """
                {"provider":{"defaultProvider":"base-codex","providers":[
                  {"id":"base-codex","api":"codex"}, {"id":"plain","api":"responses"}]}}
                """);
        Files.writeString(home.resolve("configuration.json"), """
                {"provider":{"providers":[{"id":"overlay-codex","baseUrl":"https://example.invalid/codex"}]}}
                """);
        final var args = new ArrayList<>(command);
        args.addAll(List.of(
                "--storageHome", root.resolve("ordinary").toString(),
                "--configuration-json", base.toString(),
                "--bestie-home", home.toString(),
                "--bestie-execution-tempRoot", root.resolve("scratch").toString(),
                "--interactiveLogin-enabled", "true"));
        return ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, Args.class, () -> new Args(command.contains("--help") ? command : args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .start();
    }
}
