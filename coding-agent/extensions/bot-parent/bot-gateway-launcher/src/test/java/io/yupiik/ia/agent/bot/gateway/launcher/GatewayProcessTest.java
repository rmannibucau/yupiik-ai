/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bot.gateway.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.ia.agent.bot.gateway.ProviderServicesGateway;
import io.yupiik.ia.agent.bot.gateway.transport.GatewayTransport;
import io.yupiik.ia.agent.core.configuration.ProviderBudgetConfiguration;
import io.yupiik.ia.agent.github.execution.RestrictedServicesGateway;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(90)
class GatewayProcessTest {
    private static final String PASSWORD = "test-password";
    private static final String ROUTE = "/inference/12345678-1234-1234-1234-123456789abc/chat/completions";
    private static final String TOKEN = "a".repeat(43);

    @TempDir
    private static Path directory;

    private static Path keyStore;

    @BeforeAll
    static void tls() throws Exception {
        keyStore = directory.resolve("gateway.p12");
        final var log = directory.resolve("keytool.log");
        final var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-J-XX:TieredStopAtLevel=1",
                        "-J-XX:ActiveProcessorCount=2",
                        "-genkeypair",
                        "-alias",
                        "gateway",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keyStore.toString(),
                        "-storepass",
                        PASSWORD,
                        "-keypass",
                        PASSWORD,
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=dns:localhost",
                        "-validity",
                        "2",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void managedGatewaysServeUntilExpiryUsingOnlyTheirOwnCredentials() throws Exception {
        for (final var mode : List.of("provider", "restricted")) {
            final var config = settings(mode, 0, 1);
            final long start = System.nanoTime();
            final var environment = "provider".equals(mode)
                    ? Map.of("TLS_PASSWORD", PASSWORD, ProviderServicesGateway.YCA_SERVICES_PROVIDER_TOKEN, TOKEN)
                    : credentials();
            assertEquals(0, launch(mode, "--config", config, environment, null));
            assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(900));
        }
    }

    @Test
    void checkIsBoundedQuietAndNeedsOnlyTlsPassword() throws Exception {
        // Keep the fixture alive across all probes, including slower container startup.
        // Each check still has its own bounded socket and child-process deadlines.
        final var policy = provider(0, 120);
        final int port;
        try (final var gateway = new ProviderServicesGateway(
                policy,
                Configuration.of(
                        Map.of("TLS_PASSWORD", PASSWORD, ProviderServicesGateway.YCA_SERVICES_PROVIDER_TOKEN, TOKEN)),
                new ProviderBudgetConfiguration(null, null, null))) {
            port = gateway.port();
            // Both settings decoders reach the same password lookup. Cover each password source
            // once through the packaged launcher, without supplying any serving credentials.
            final var config = settings("provider", port, 30);
            assertEquals(0, launch("provider", "--check", config, Map.of("TLS_PASSWORD", PASSWORD), null));
            assertEquals(
                    0,
                    launch(
                            "restricted",
                            "--check",
                            settings("restricted", port, 30),
                            Map.of("TLS_PASSWORD", "wrong-environment-password"),
                            PASSWORD));
            // Both modes use the same TLS probe after loading their settings. Exercise its
            // bad-password path once, with a live listener so it cannot pass on refusal alone.
            assertEquals(1, launch("provider", "--check", config, Map.of("TLS_PASSWORD", "wrong-password"), null));
        }
        final var config = settings("restricted", port, 30);
        assertEquals(1, launch("restricted", "--check", config, Map.of("TLS_PASSWORD", PASSWORD), null));
    }

    @Test
    void terminationStopsTheManagedListener() throws Exception {
        // Verify TLS readiness in this JVM; the separate check test covers the --check process.
        final var tls = GatewayTransport.tls(keyStore.toString(), "localhost", PASSWORD);
        for (final var mode : List.of("provider", "restricted")) {
            final int port;
            try (final var available = new ServerSocket(0)) {
                port = available.getLocalPort();
            }
            final var config = settings(mode, port, 60);
            final var log = Files.createTempFile(directory, "termination-", ".log");
            final var environment = "provider".equals(mode)
                    ? Map.of("TLS_PASSWORD", PASSWORD, ProviderServicesGateway.YCA_SERVICES_PROVIDER_TOKEN, TOKEN)
                    : credentials();
            final var process = process(mode, "--config", config, environment, null)
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            try {
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                boolean listening = false;
                while (process.isAlive() && System.nanoTime() < deadline) {
                    try {
                        GatewayTransport.check(tls, "localhost", port);
                        listening = true;
                        break;
                    } catch (final IOException notReady) {
                        Thread.sleep(25);
                    }
                }
                assertTrue(listening, "Gateway did not accept TLS: " + Files.readString(log));
                process.destroy();
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "SIGTERM did not terminate the gateway");
                try (final var released = new ServerSocket()) {
                    released.setReuseAddress(true);
                    released.bind(new InetSocketAddress("localhost", port));
                }
                assertEquals("", Files.readString(log));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Gateway child was not reaped");
            }
        }
    }

    @Test
    void invalidSettingsFailWithoutPrintingPrivateInput() throws Exception {
        final var config = directory.resolve("invalid.json");
        Files.writeString(config, "{\"keyStore\":\"private-value-must-not-escape\"}");
        assertEquals(1, launch("provider", "--check", config, Map.of(), null));
        assertEquals(1, launch("restricted", "--check", config, Map.of(), null));
    }

    @Test
    void occupiedListenerFailsWithOnlyARedactedDiagnosticAndTerminates() throws Exception {
        try (final var occupied = new ServerSocket(0)) {
            for (final var mode : List.of("provider", "restricted")) {
                final var config = settings(mode, occupied.getLocalPort(), 30);
                final var environment = "provider".equals(mode)
                        ? Map.of("TLS_PASSWORD", PASSWORD, ProviderServicesGateway.YCA_SERVICES_PROVIDER_TOKEN, TOKEN)
                        : credentials();
                assertEquals(1, launch(mode, "--config", config, environment, null));
            }
        }
    }

    private static int launch(
            final String mode,
            final String operation,
            final Path config,
            final Map<String, String> environment,
            final String passwordProperty)
            throws Exception {
        final var log = Files.createTempFile(directory, "process-", ".log");
        final var process = process(mode, operation, config, environment, passwordProperty)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Gateway lifecycle did not terminate");
            final var expected = "--config".equals(operation) && process.exitValue() != 0
                    ? "Services gateway unavailable" + System.lineSeparator()
                    : "";
            assertEquals(expected, Files.readString(log));
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }

    private static ProcessBuilder process(
            final String mode,
            final String operation,
            final Path config,
            final Map<String, String> environment,
            final String passwordProperty) {
        // The same observable contract can be rerun against each packaged artifact by the owning build.
        final var executable = System.getProperty("gateway.test.executable");
        final var jar = System.getProperty("gateway.test.jar");
        final var command = new ArrayList<String>();
        if (executable != null) {
            command.add(executable);
            command.add("-Dfusion.launcher.useHook=true");
            command.add("-Djava.util.logging.SimpleFormatter.format=%5$s%n");
            if (passwordProperty != null) {
                command.add("-DTLS_PASSWORD=" + passwordProperty);
            }
        } else {
            command.addAll(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    // Exercise discovery without jdk.compiler, as in the services JRE image.
                    "--limit-modules=java.se,jdk.httpserver,jdk.crypto.ec",
                    "-XX:TieredStopAtLevel=1",
                    "-XX:ActiveProcessorCount=2",
                    "-XX:+UseSerialGC",
                    "-Xmx64m",
                    "-Dfusion.launcher.useHook=true",
                    "-Djava.util.logging.SimpleFormatter.format=%5$s%n"));
            if (passwordProperty != null) {
                command.add("-DTLS_PASSWORD=" + passwordProperty);
            }
            if (jar != null) {
                command.addAll(List.of("-jar", jar));
            } else {
                command.addAll(List.of(
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        "io.yupiik.fusion.framework.api.main.Launcher"));
            }
        }
        command.addAll(List.of(mode, operation, config.toString()));
        final var builder = new ProcessBuilder(command);
        builder.environment().clear();
        builder.environment().putAll(environment);
        return builder;
    }

    private static Path settings(final String mode, final int port, final long lifetime) throws Exception {
        final Object settings = "provider".equals(mode)
                ? provider(port, lifetime)
                : new RestrictedServicesGateway.Settings(
                        "localhost",
                        port,
                        keyStore.toString(),
                        "TLS_PASSWORD",
                        "/context/12345678-1234-1234-1234-123456789abc",
                        "http://127.0.0.1:9",
                        ROUTE,
                        "http://127.0.0.1:9/v1/chat/completions",
                        lifetime,
                        1,
                        1024,
                        1024);
        final var file = Files.createTempFile(directory, mode, ".json");
        try (final var json = TestJsonMappers.forModels(
                Configuration.of(Map.of()),
                ProviderServicesGateway.Settings.class,
                RestrictedServicesGateway.Settings.class)) {
            Files.writeString(file, json.toString(settings));
        }
        return file;
    }

    private static ProviderServicesGateway.Settings provider(final int port, final long lifetime) {
        return new ProviderServicesGateway.Settings(
                "localhost",
                port,
                keyStore.toString(),
                "TLS_PASSWORD",
                ROUTE,
                "http://127.0.0.1:9/v1/chat/completions",
                lifetime,
                1,
                1024,
                1024,
                1);
    }

    private static Map<String, String> credentials() {
        return Map.of(
                "TLS_PASSWORD",
                PASSWORD,
                ProviderServicesGateway.YCA_SERVICES_PROVIDER_TOKEN,
                TOKEN,
                RestrictedServicesGateway.YCA_CONTEXT_TOKEN,
                TOKEN,
                RestrictedServicesGateway.YCA_CONTEXT_GIT_TOKEN,
                TOKEN);
    }
}
