/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Synthetic offline archive and DOM only: no app, browser, network or runtime-directory dependency. */
@Timeout(45)
class SecretsBrowserStaticArtifactTest {
    @TempDir
    private Path directory;

    @Test
    void canonicalGeneratorBindingAndPredicateRejectUnsafeSurfaces() throws Exception {
        final var jar = directory.resolve("synthetic.jar");
        final var html = """
            <!doctype html><html><head><title>Safe fixture</title></head><body><main>Safe</main>
            <script>const longMask = 'ab****yz'; const shortMask = '********';</script>
            <script>const otherFixture = 1;</script></body></html>
            """;
        try (final var output = new JarOutputStream(Files.newOutputStream(jar))) {
            for (final var name : List.of("index.html", "viewer.html")) {
                Files.writeString(directory.resolve(name), html);
                output.putNextEntry(new JarEntry("META-INF/bestie/ui/" + name));
                output.write(html.getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        final var inline = "<script>const longMask = 'ab****yz'; const shortMask = '********';</script>";
        final var unsafeSlots = List.of(
                inline.replace("<script>", "<script src='/unknown.js'>"),
                inline.replace("<script>", "<script src='https://unknown.invalid/script.js'>"),
                inline.replace("<script>", "<script src=''>"),
                inline.replace("<script>", "<script src='data:text/javascript,void 0'>"),
                "<svg>" + inline + "</svg>",
                "<svg>" + inline.replace("<script>", "<script href='https://unknown.invalid/script.js'>") + "</svg>",
                "<svg xmlns:xlink='http://www.w3.org/1999/xlink'>"
                        + inline.replace("<script>", "<script xlink:href='https://unknown.invalid/script.js'>")
                        + "</svg>");
        final var names = List.of("index.html", "viewer.html");
        for (var member = 0; member < names.size(); member++) {
            for (var slot = 0; slot < unsafeSlots.size(); slot++) {
                final var unsafe = directory.resolve("unsafe-" + member + "-" + slot + ".jar");
                try (final var output = new JarOutputStream(Files.newOutputStream(unsafe))) {
                    for (var entry = 0; entry < names.size(); entry++) {
                        output.putNextEntry(new JarEntry("META-INF/bestie/ui/" + names.get(entry)));
                        output.write((entry == member ? html.replace(inline, unsafeSlots.get(slot)) : html)
                                .getBytes(StandardCharsets.UTF_8));
                        output.closeEntry();
                    }
                }
            }
        }
        final var root =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        final var script = """
            import { regression } from './src/test/browser/static-artifact-regression.mjs';
            await regression(process.argv[1], process.argv[2], process.argv[3]);
            """;
        final var output = directory.resolve("node.log");
        final var child = new ProcessBuilder(
                        System.getProperty("bestie.browser.node", "node"),
                        "--input-type=module",
                        "-e",
                        script,
                        jar.toString(),
                        root,
                        directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), "Pure Node regression deadline");
            assertEquals(0, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(3, TimeUnit.SECONDS), "Owned pure-test Node termination unconfirmed");
            }
        }
    }
}
