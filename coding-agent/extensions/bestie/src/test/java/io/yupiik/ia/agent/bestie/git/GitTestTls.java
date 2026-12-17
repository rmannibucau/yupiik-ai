/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Shares only the synthetic loopback identity, never listeners, TLS sessions or grant credentials. */
public final class GitTestTls {
    private static final String PASSWORD = "test-password";
    private static byte[] identity;

    private GitTestTls() {}

    public static SSLContext context(final Path directory) throws Exception {
        return context(directory, null);
    }

    static SSLContext context(final Path directory, final Path certificate) throws Exception {
        final var store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(identity(directory)), PASSWORD.toCharArray());
        if (certificate != null) {
            // Native Git needs the public certificate in PEM form, not a second keytool process.
            final var pem = Base64.getMimeEncoder(64, new byte[] {'\n'})
                    .encodeToString(store.getCertificate("local").getEncoded());
            Files.writeString(certificate, "-----BEGIN CERTIFICATE-----\n" + pem + "\n-----END CERTIFICATE-----\n");
        }
        final var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }

    private static synchronized byte[] identity(final Path directory) throws Exception {
        if (identity == null) {
            final var file = directory.resolve("upstream.p12");
            final var log = directory.resolve("keytool.log");
            final var process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "keytool")
                                    .toString(),
                            "-J-XX:TieredStopAtLevel=1",
                            "-J-XX:ActiveProcessorCount=2",
                            "-genkeypair",
                            "-alias",
                            "local",
                            "-keyalg",
                            "RSA",
                            "-keysize",
                            "2048",
                            "-validity",
                            "2",
                            "-dname",
                            "CN=localhost",
                            "-ext",
                            "SAN=IP:127.0.0.1,DNS:localhost",
                            "-storetype",
                            "PKCS12",
                            "-keystore",
                            file.toString(),
                            "-storepass",
                            PASSWORD,
                            "-keypass",
                            PASSWORD,
                            "-noprompt")
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "loopback keytool deadline");
                assertEquals(0, process.exitValue(), Files.readString(log));
                identity = Files.readAllBytes(file);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                }
            }
        }
        return identity;
    }
}
