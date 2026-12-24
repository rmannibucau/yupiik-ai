/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.maven;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenLegacyPasswordTest {
    // Fixtures generated with Plexus Cipher 2.0 using the Maven 3 master passphrase.
    private static final String ENCRYPTED_MASTER = "{4OjnNOkofgYHMo3H9rzcMrNsGb3J1GrP3pAR/zJoXfg=}";
    private static final String ENCRYPTED_PASSWORD =
            "{6YE0TQdPtk4HuYxYSGDNHumoMZdggOKjVDrb6RlWK+x08qHOtPSQU/A/s56Jl85YX9xcUMWQf99hePxqTdiE+w==}";
    private static final String PASSWORD = "sample-password:with punctuation!";

    private final MavenCipherer cipherer = new MavenCipherer();

    @TempDir
    Path directory;

    @Test
    void decryptsLegacyPasswordWithSiblingMaster() throws Exception {
        final var settings = MavenSettings.read(
                writeSettings("annotation " + ENCRYPTED_PASSWORD).toString(), cipherer);
        writeMaster(directory.resolve("settings-security.xml"));

        final var request = request();
        assertTrue(settings.authenticate("legacy", request));
        assertBasic(PASSWORD, request);
    }

    @Test
    void explicitSecurityFileTakesPrecedenceOverSibling() throws Exception {
        final var settingsPath = writeSettings(ENCRYPTED_PASSWORD);
        Files.writeString(directory.resolve("settings-security.xml"), "not XML");
        final var override = writeMaster(directory.resolve("custom-security.xml"));

        final var request = request();
        assertTrue(MavenSettings.read(settingsPath.toString(), cipherer, override.toString())
                .authenticate("legacy", request));
        assertBasic(PASSWORD, request);
    }

    @Test
    void missingOrInvalidSecurityFileDoesNotAffectOtherServers() throws Exception {
        final var settings =
                MavenSettings.read(writeSettings(ENCRYPTED_PASSWORD).toString(), cipherer);
        assertRejected(settings);
        Files.writeString(directory.resolve("settings-security.xml"), """
                <!DOCTYPE settingsSecurity [<!ENTITY secret SYSTEM "file:///not-read">]>
                <settingsSecurity><master>&secret;</master></settingsSecurity>
                """);
        assertRejected(settings);

        final var request = request();
        assertFalse(settings.authenticate("unmatched", request));
        assertTrue(settings.authenticate("plain", request));
        assertBasic("plain-password", request);
    }

    @Test
    void rejectsMalformedLegacyCiphertext() throws Exception {
        writeMaster(directory.resolve("settings-security.xml"));
        assertRejected(MavenSettings.read(writeSettings("{bad!payload}").toString(), cipherer));
        assertRejected(MavenSettings.read(writeSettings("{AAAA}").toString(), cipherer));
    }

    @Test
    void readsMaven4TaggedLegacyCiphertext() throws Exception {
        writeMaster(directory.resolve("settings-security.xml"));
        final var tagged = "{[name=legacy,version=4.2]" + ENCRYPTED_PASSWORD.substring(1);
        final var settings = MavenSettings.read(writeSettings(tagged).toString(), cipherer);
        final var request = request();
        assertTrue(settings.authenticate("legacy", request));
        assertBasic(PASSWORD, request);
    }

    private void assertRejected(final MavenSettings settings) {
        final var request = request();
        final var failure = assertThrows(IOException.class, () -> settings.authenticate("legacy", request));
        assertEquals("Cannot decrypt Maven password with legacy settings-security.xml", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertTrue(request.build().headers().firstValue("Authorization").isEmpty());
    }

    private Path writeSettings(final String password) throws IOException {
        return Files.writeString(directory.resolve("settings.xml"), """
                <settings><servers>
                  <server><id>legacy</id><username>demo</username><password>%s</password></server>
                  <server><id>plain</id><username>demo</username><password>plain-password</password></server>
                </servers></settings>
                """.formatted(password));
    }

    private static Path writeMaster(final Path path) throws IOException {
        return Files.writeString(
                path, "<settingsSecurity><master>" + ENCRYPTED_MASTER + "</master></settingsSecurity>");
    }

    private static HttpRequest.Builder request() {
        return HttpRequest.newBuilder(URI.create("https://example.invalid/repository"));
    }

    private static void assertBasic(final String password, final HttpRequest.Builder request) {
        assertEquals(
                "Basic " + Base64.getEncoder().encodeToString(("demo:" + password).getBytes(UTF_8)),
                request.build().headers().firstValue("Authorization").orElseThrow());
    }
}
