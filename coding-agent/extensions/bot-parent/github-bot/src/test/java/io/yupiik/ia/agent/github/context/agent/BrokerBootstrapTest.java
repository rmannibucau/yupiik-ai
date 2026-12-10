/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.github.context.agent;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.exception.NoMatchingBeanException;
import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.internal.framework.JsonModule;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.github.GithubBotModule;
import io.yupiik.ia.agent.github.support.TestJava;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Type;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BrokerBootstrapTest {
    @TempDir
    private Path temporary;

    @Test
    void explicitModulesDecodeResponseButNeverStartApplicationBeansOrListeners() throws Exception {
        final var bytes = new ByteArrayOutputStream();
        try (final var output = new PrintStream(bytes)) {
            try (final var container = ConfiguringContainer.of()
                    .disableAutoDiscovery(true)
                    .register(module(output), new JsonModule(), new GithubBotModule(), new UnrelatedModule())
                    .start()) {
                try (final var mapper = container.lookup(JsonMapper.class);
                        final var configuration = container.lookup(Configuration.class);
                        final var source = container.lookup(AgentBrokerSource.class)) {
                    assertNotNull(source.instance());
                    assertEquals(
                            new ContextClient.RpcResponse(true, Map.of("value", "decoded")),
                            mapper.instance()
                                    .fromString(
                                            ContextClient.RpcResponse.class,
                                            "{\"ok\":true,\"body\":{\"value\":\"decoded\"}}"));
                    assertTrue(configuration
                            .instance()
                            .get("fusion.json.maxStringLength")
                            .isEmpty());
                    assertThrows(NoMatchingBeanException.class, () -> container.lookup(UnrelatedModule.class));
                }
            }
            output.print("still borrowed");
            output.flush();
            assertEquals("still borrowed", bytes.toString());
        }
    }

    @Test
    void normalBootstrapIgnoresThrowingDiscoveryProviderAndAmbientJsonSettings() throws Exception {
        final var descriptor =
                temporary.resolve("META-INF/services/io.yupiik.fusion.framework.api.container.FusionModule");
        Files.createDirectories(descriptor.getParent());
        Files.writeString(descriptor, "missing.ThrowingProvider\n");
        final var result = launch("normal", "-Dfusion.json.maxStringLength=not-a-number");
        assertEquals(1, result.exit()); // Missing broker token, not a service-loader or mapper initialization failure.
        assertTrue(
                result.output().startsWith("Broker source operation failed: stage=context_prepare code=REJECTED"),
                result.output());
        assertFalse(result.output().contains("Exception"), result.output());
        assertFalse(result.output().contains("missing.ThrowingProvider"), result.output());
        assertFalse(result.output().contains("not-a-number"), result.output());
    }

    @Test
    void credentialCallbackCannotLoadJsonOrProviderModules() throws Exception {
        final var result = launch("credential");
        assertEquals(0, result.exit(), result.output());
        assertEquals("", result.output());
    }

    @Test
    void startupFailureIsSanitizedBeforeAnyOperationIsCreated() throws Exception {
        final var result = launch("startup-failure");
        assertEquals(1, result.exit());
        assertTrue(
                result.output().startsWith("Broker source operation failed: stage=validation code=REJECTED"),
                result.output());
        assertFalse(result.output().contains("startup-secret"), result.output());
        assertFalse(result.output().contains("Exception"), result.output());
    }

    private static FusionModule module(final PrintStream output) throws Exception {
        final var optionsClass = Class.forName(AgentBrokerSource.class.getName() + "$Options");
        final var parse = optionsClass.getDeclaredMethod("parse", String[].class);
        parse.setAccessible(true);
        final var options = parse.invoke(null, (Object) flags("init"));
        final var moduleClass = Class.forName(AgentBrokerSource.class.getName() + "$BrokerModule");
        final var constructor = moduleClass.getDeclaredConstructor(optionsClass, Stdout.class);
        constructor.setAccessible(true);
        return (FusionModule) constructor.newInstance(options, new Stdout(output));
    }

    private Result launch(final String mode, final String... jvmOptions) throws Exception {
        final var command = TestJava.javaCommand(jvmOptions);
        command.addAll(
                List.of("-cp", temporary + File.pathSeparator + classpath(), IsolatedMain.class.getName(), mode));
        final var log = temporary.resolve(mode + ".log");
        final var builder = new ProcessBuilder(command)
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().clear();
        builder.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HOME", temporary.toString()));
        final var child = builder.start();
        try {
            child.getOutputStream().close();
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Subprocess deadline");
            return new Result(child.exitValue(), Files.readString(log));
        } finally {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
        }
    }

    private static String classpath() {
        return Arrays.stream(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                        .split(File.pathSeparator))
                .map(it -> Path.of(it).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
    }

    private static String[] flags(final String... command) {
        final var flags = new ArrayList<>(List.of(
                "--endpoint",
                "https://localhost:1/context/12345678-1234-1234-1234-123456789abc/rpc",
                "--repository",
                "owner/repo",
                "--head",
                "a".repeat(40),
                "--max-depth",
                "8",
                "--max-bytes",
                "1048576",
                "--timeout",
                "2"));
        flags.addAll(List.of(command));
        return flags.toArray(String[]::new);
    }

    private record Result(int exit, String output) {}

    private static final class UnrelatedModule implements FusionModule {
        @Override
        public Stream<FusionBean<?>> beans() {
            return Stream.of(new ProvidedInstanceBean<>(DefaultScoped.class, UnrelatedModule.class, () -> {
                throw new AssertionError("Unrelated bean must not be constructed");
            }));
        }

        @Override
        public Stream<FusionListener<?>> listeners() {
            return Stream.of(new FusionListener<Start>() {
                @Override
                public Type eventType() {
                    return Start.class;
                }

                @Override
                public void onEvent(final RuntimeContainer container, final Start event) {
                    throw new AssertionError("Unrelated listener must not run");
                }
            });
        }
    }

    /** A fresh classloader makes forbidden module loading observable, rather than merely checking discovery. */
    public static final class IsolatedMain {
        public static void main(final String... args) throws Exception {
            final var urls = Arrays.stream(classpath().split(File.pathSeparator))
                    .map(Path::of)
                    .map(Path::toUri)
                    .map(uri -> {
                        try {
                            return uri.toURL();
                        } catch (final MalformedURLException error) {
                            throw new IllegalStateException(error);
                        }
                    })
                    .toArray(URL[]::new);
            try (final var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
                @Override
                protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (args[0].equals("credential")
                            && (name.equals("io.yupiik.fusion.json.internal.framework.JsonModule")
                                    || name.equals("io.yupiik.ia.agent.github.GithubBotModule")
                                    || name.equals("io.yupiik.fusion.json.internal.JsonMapperImpl"))) {
                        throw new AssertionError("Credential loaded forbidden module: " + name);
                    }
                    if (args[0].equals("startup-failure")
                            && name.equals("io.yupiik.fusion.json.internal.framework.JsonModule")) {
                        throw new IllegalStateException("startup-secret");
                    }
                    return super.loadClass(name, resolve);
                }
            }) {
                Thread.currentThread().setContextClassLoader(loader);
                final var main = loader.loadClass("io.yupiik.ia.agent.github.context.agent.AgentBrokerSource")
                        .getMethod("main", String[].class);
                main.invoke(
                        null, (Object) (args[0].equals("credential") ? flags("credential", "erase") : flags("init")));
            }
        }
    }
}
