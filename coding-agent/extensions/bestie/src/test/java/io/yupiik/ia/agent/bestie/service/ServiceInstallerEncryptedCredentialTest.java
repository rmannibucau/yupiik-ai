/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.framework.api.container.configuration.ConfigurationImpl;
import io.yupiik.ia.agent.bestie.storage.BestieJournal.JournalException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Rendering/parser checks only: no credential decryption or manager/service activation. */
@EnabledOnOs(OS.LINUX)
class ServiceInstallerEncryptedCredentialTest {
    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothLaunchersAndLearningUseOnlyEncryptedLoading(final boolean nativeLauncher) throws Exception {
        final var credential = blob("vault %d $ quote\" backslash\\ encrypted");
        final var bundle = new ServiceInstaller().generate(request(nativeLauncher, credential));
        final var directive = "LoadCredentialEncrypted=" + "bestie-vault:"
                + directory.toString().replace("%", "%%") + "/vault %%d $ quote\" backslash\\ encrypted";
        for (final var name : List.of("bestie.service", "bestie-learn.service")) {
            final var unit = bundle.files().get(name);
            assertEquals(
                    List.of(directive),
                    unit.lines()
                            .filter(line -> line.startsWith("LoadCredentialEncrypted="))
                            .toList(),
                    unit);
            assertTrue(unit.contains("\nEnvironment=\"YCA_BESTIE_VAULT_CREDENTIALFILE=%d/bestie-vault\"\n"), unit);
            assertFalse(unit.contains("CREDENTIALFILE=%%d/"));
            assertTrue(unit.contains("\"--interactive\" \"false\""));
            assertFalse(unit.contains("LoadCredential="));
            assertFalse(unit.contains("SetCredential"));
            assertFalse(unit.contains("--yca-bestie-vault-credentialFile"));
            assertFalse(unit.contains("fixture opaque encrypted bytes"));
            assertFalse(unit.lines()
                    .filter(line -> line.startsWith("ExecStart="))
                    .findFirst()
                    .orElseThrow()
                    .contains("vault"));
        }
        assertFalse(bundle.files().get("bestie-learn.timer").contains("Credential"));
        assertEquals("fixture opaque encrypted bytes", Files.readString(credential));
        assertFalse(Files.exists(directory.resolve("bestie.service")));
    }

    @Test
    void omissionDoesNotIntroduceCredentialOrPromptConfiguration() throws Exception {
        for (final var unit :
                new ServiceInstaller().generate(request(true, null)).files().values()) {
            assertFalse(unit.contains("Credential"));
            assertFalse(unit.contains("CREDENTIALFILE"));
        }
    }

    @Test
    void rejectsUnsafeMissingOrNonPrivateBlobsWithoutReadingThem() throws Exception {
        final var valid = blob("private");
        final var symlink = Files.createSymbolicLink(directory.resolve("symlink"), valid);
        final var parentLink = Files.createSymbolicLink(directory.resolve("parent-link"), directory);
        final var publicBlob = blob("public");
        Files.setPosixFilePermissions(publicBlob, PosixFilePermissions.fromString("rw-r--r--"));
        final var privateDirectory = Files.createDirectory(directory.resolve("not-a-file"));
        Files.setPosixFilePermissions(privateDirectory, PosixFilePermissions.fromString("rwx------"));
        final var hardlink = Files.createLink(directory.resolve("hardlink"), valid);
        for (final var invalid : List.of(
                Path.of("relative"),
                directory.resolve("missing"),
                symlink,
                parentLink.resolve("public"),
                publicBlob,
                privateDirectory,
                hardlink,
                directory.resolve("child/../private"),
                directory.resolve("bad\nEnvironment=INJECTED=true"))) {
            assertThrows(
                    JournalException.class,
                    () -> new ServiceInstaller().generate(request(true, invalid)),
                    invalid.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"trailing space ", "trailing backslash\\"})
    void rejectsPathsThatUnitFileParsingWouldChange(final String name) throws Exception {
        final var request = request(true, blob(name));
        final var failure = assertThrows(JournalException.class, () -> new ServiceInstaller().generate(request));
        assertEquals("invalid-definition", failure.code());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realSystemdParserAcceptsEncryptedDirectiveAndControlledSpecifier(final boolean nativeLauncher)
            throws Exception {
        final var verifier = Path.of("/usr/bin/systemd-analyze");
        assumeTrue(Files.isExecutable(verifier), "systemd parser required");
        final var bundle = new ServiceInstaller().generate(request(nativeLauncher, blob("encrypted %d $ \" \\ blob")));
        for (final var entry : bundle.files().entrySet()) {
            Files.writeString(directory.resolve(entry.getKey()), entry.getValue());
        }
        final var log = directory.resolve("verify.log");
        // Host dependency units also expand %t; keep their Unix socket paths short and fixture-owned.
        final var runtime = Files.createDirectory(
                directory.resolve("runtime"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var builder = new ProcessBuilder(
                        verifier.toString(),
                        "--user",
                        "verify",
                        directory.resolve("bestie.service").toString(),
                        directory.resolve("bestie-learn.service").toString(),
                        directory.resolve("bestie-learn.timer").toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Owned verifier must terminate");
            final var diagnostic = Files.readString(log);
            assertEquals(0, process.exitValue(), diagnostic);
            assertFalse(diagnostic.contains("Failed"), diagnostic);
            assertFalse(diagnostic.contains("Unknown"), diagnostic);
            assertFalse(diagnostic.toLowerCase(Locale.ROOT).contains("ignoring"), diagnostic);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(2, TimeUnit.SECONDS), "Owned verifier must be reaped");
            }
        }
    }

    private Path blob(final String name) throws Exception {
        return Files.writeString(
                Files.createFile(
                        directory.resolve(name),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))),
                "fixture opaque encrypted bytes");
    }

    @Test
    void renderedEnvironmentResolvesTheActualFusionCredentialKeyInAnIsolatedJvm() throws Exception {
        final var unit = new ServiceInstaller()
                .generate(request(false, blob("encrypted")))
                .files()
                .get("bestie.service");
        final var line = unit.lines()
                .filter(value -> value.startsWith("Environment=\"YCA_BESTIE_VAULT_CREDENTIALFILE="))
                .findFirst()
                .orElseThrow();
        // Model only systemd's documented %d substitution, not any application-side expansion.
        final var assignment =
                line.substring("Environment=\"".length(), line.length() - 1).replace("%d", directory.toString());
        final var separator = assignment.indexOf('=');
        final var log = directory.resolve("configuration.log");
        final var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-XX:ActiveProcessorCount=2",
                "-XX:+UseSerialGC",
                "-cp",
                System.getProperty("java.class.path"),
                ConfigurationProbe.class.getName());
        builder.environment().clear();
        builder.environment().put(assignment.substring(0, separator), assignment.substring(separator + 1));
        final var process =
                builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Configuration probe must terminate");
            assertEquals(0, process.exitValue(), Files.readString(log));
            assertEquals(
                    directory.resolve("bestie-vault").toString(),
                    Files.readString(log).strip());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(2, TimeUnit.SECONDS), "Owned configuration probe must be reaped");
            }
        }
    }

    /** Child process proves the installed Fusion environment mapping without mutating JVM globals. */
    public static final class ConfigurationProbe {
        public static void main(final String[] args) {
            System.out.println(new ConfigurationImpl(List.of())
                    .get("yca.bestie.vault.credentialFile")
                    .orElseThrow());
        }
    }

    private ServiceInstaller.Request request(final boolean nativeLauncher, final Path credential) throws Exception {
        final var home = directory.resolve("home");
        Files.createDirectories(home);
        Files.writeString(home.resolve("configuration.json"), "{}");
        final var base = Files.writeString(directory.resolve("base.json"), "{}");
        final var java = Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
        final var jar = Files.writeString(directory.resolve("fixture.jar"), "never executed");
        return new ServiceInstaller.Request(
                home,
                base,
                nativeLauncher ? java : null,
                nativeLauncher ? null : java,
                nativeLauncher ? null : jar,
                60L,
                credential);
    }
}
