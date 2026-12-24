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

import static io.yupiik.ia.agent.maven.MavenSettings.child;
import static io.yupiik.ia.agent.maven.MavenSettings.children;
import static io.yupiik.ia.agent.maven.MavenSettings.readXml;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

/** Read-only interoperability with Maven credentials from trusted user settings. */
@ApplicationScoped
public class MavenCipherer {
    private static final Pattern DECORATED = Pattern.compile(".*?[^\\\\]?\\{(.*?[^\\\\])\\}.*");
    private static final Pattern LEGACY_PAYLOAD = Pattern.compile("[A-Za-z0-9+/]++={0,2}");
    private static final Pattern MODERN_VERSION = Pattern.compile("4\\.[0-4]");
    private static final String LEGACY_SECURITY_PROPERTY = "settings.security";
    private static final String PBKDF2 = "PBKDF2WithHmacSHA512";
    private static final String AES_GCM = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int MODERN_SALT_BYTES = 16;
    private static final int TAG_BYTES = 16;
    private static final int LEGACY_SALT_BYTES = 8;
    private static final int AES_BLOCK_BYTES = 16;

    public String resolvePassword(final String password, final Path settingsPath, final String legacySecurityOverride)
            throws IOException {
        if (password.startsWith("{[")) {
            try {
                return resolveModern(password, settingsPath, legacySecurityOverride);
            } catch (final IOException
                    | ParserConfigurationException
                    | SAXException
                    | GeneralSecurityException
                    | RuntimeException e) {
                // Exceptions from XML, files, source lookups and crypto may contain sensitive input.
                throw new IOException("Cannot resolve Maven 4 password");
            }
        }
        if (!password.contains("{") || !password.contains("}")) {
            return password;
        }
        final var payload = decoratedPayload(password);
        if (payload == null && !(password.startsWith("{") && password.endsWith("}"))) {
            return password;
        }
        try {
            return resolveLegacy(payload, settingsPath, legacySecurityOverride);
        } catch (final IOException
                | ParserConfigurationException
                | SAXException
                | GeneralSecurityException
                | RuntimeException e) {
            throw new IOException("Cannot decrypt Maven password with legacy settings-security.xml");
        }
    }

    private String resolveModern(final String password, final Path settingsPath, final String legacySecurityOverride)
            throws IOException, ParserConfigurationException, SAXException, GeneralSecurityException {
        final var end = password.indexOf(']');
        if (end < 2 || !password.endsWith("}")) {
            throw new IOException();
        }
        final var attributes = new HashMap<String, String>();
        for (final var entry : password.substring(2, end).split(",", -1)) {
            final var pair = entry.split("=", 2);
            if (pair.length != 2
                    || pair[0].isBlank()
                    || pair[1].isBlank()
                    || attributes.putIfAbsent(pair[0].strip(), pair[1].strip()) != null) {
                throw new IOException();
            }
        }
        final var name = attributes.get("name");
        final var version = attributes.get("version");
        final var payload = password.substring(end + 1, password.length() - 1);
        if (name == null
                || version == null
                || !MODERN_VERSION.matcher(version).matches()
                || payload.isEmpty()
                || payload.contains("{")
                || payload.contains("}")) {
            throw new IOException();
        }
        return switch (name) {
            case "master" -> {
                final var cipher = attributes.get("cipher");
                // The KDF-qualified name introduced by Plexus Sec Dispatcher uses the same wire format.
                if (attributes.size() != 3 || (!AES_GCM.equals(cipher) && !(PBKDF2 + '/' + AES_GCM).equals(cipher))) {
                    throw new IOException();
                }
                yield decryptModern(payload, masterSource(settingsPath));
            }
            case "masterSourceLookup" -> {
                if (attributes.size() != 2) {
                    throw new IOException();
                }
                yield readSource(payload);
            }
            case "legacy" -> {
                if (attributes.size() != 2) {
                    throw new IOException();
                }
                yield resolveLegacy(payload, settingsPath, legacySecurityOverride);
            }
            default -> throw new IOException();
        };
    }

    private String masterSource(final Path settingsPath)
            throws IOException, ParserConfigurationException, SAXException {
        final var root = readXml(
                securityPath(settingsPath, "maven.settings.security", "settings-security4.xml"), "settingsSecurity");
        final var configurations = children(child(root, "configurations"), "configuration").stream()
                .filter(config -> "master".equals(text(child(config, "name"))))
                .toList();
        if (configurations.size() != 1) {
            throw new IOException();
        }
        final var sources = children(child(configurations.getFirst(), "properties"), "property").stream()
                .filter(property -> "source".equals(text(child(property, "name"))))
                .toList();
        if (sources.size() != 1) {
            throw new IOException();
        }
        final var values = children(sources.getFirst(), "value");
        if (values.size() != 1) {
            throw new IOException();
        }
        return text(values.getFirst());
    }

    private static String text(final Element element) {
        return element == null ? null : element.getTextContent().strip();
    }

    private static String readSource(final String source) throws IOException {
        final var separator = source.indexOf(':');
        if (separator <= 0 || separator == source.length() - 1) {
            throw new IOException();
        }
        final var target = source.substring(separator + 1);
        final var secret =
                switch (source.substring(0, separator)) {
                    case "env" -> System.getenv(target);
                    case "system-property" -> System.getProperty(target);
                    case "file" -> {
                        final var file = Path.of(target);
                        if (!file.isAbsolute() || !Files.isRegularFile(file)) {
                            throw new IOException();
                        }
                        try (final var lines = Files.lines(file, UTF_8)) {
                            yield lines.filter(line -> !line.startsWith("#"))
                                    .findFirst()
                                    .map(String::trim)
                                    .orElse(null);
                        }
                    }
                    default -> throw new IOException();
                };
        if (secret == null) {
            throw new IOException();
        }
        return secret;
    }

    private Path securityPath(final Path settingsPath, final String property, final String sibling) {
        final var override = System.getProperty(property);
        return override == null ? settingsPath.resolveSibling(sibling) : Path.of(override);
    }

    private String resolveLegacy(final String payload, final Path settingsPath, final String legacySecurityOverride)
            throws IOException, ParserConfigurationException, SAXException, GeneralSecurityException {
        if (payload == null || !LEGACY_PAYLOAD.matcher(payload).matches()) {
            throw new IOException();
        }
        final var path = legacySecurityOverride == null
                ? securityPath(settingsPath, LEGACY_SECURITY_PROPERTY, "settings-security.xml")
                : Path.of(legacySecurityOverride);
        final var root = readXml(path, "settingsSecurity");
        final var masters = children(root, "master");
        if (masters.size() != 1 || child(root, "relocation") != null) {
            throw new IOException();
        }
        final var masterPayload = decoratedPayload(text(masters.getFirst()));
        if (masterPayload == null || !LEGACY_PAYLOAD.matcher(masterPayload).matches()) {
            throw new IOException();
        }
        return decryptLegacy(payload, decryptLegacy(masterPayload, LEGACY_SECURITY_PROPERTY));
    }

    private static String decoratedPayload(final String value) {
        final var matcher = DECORATED.matcher(value);
        return matcher.matches() || matcher.find() ? matcher.group(1) : null;
    }

    // Maven 3's Plexus Cipher 2.0 PBECipher envelope: salt, trailer length, CBC data, trailer.
    private static String decryptLegacy(final String payload, final String password) throws GeneralSecurityException {
        final var bytes = Base64.getDecoder().decode(payload);
        final var offset = LEGACY_SALT_BYTES + 1;
        if (bytes.length < offset + AES_BLOCK_BYTES || bytes.length % AES_BLOCK_BYTES != 0) {
            throw new GeneralSecurityException();
        }
        final var trailer = Byte.toUnsignedInt(bytes[LEGACY_SALT_BYTES]);
        final var size = bytes.length - offset - trailer;
        if (trailer < 1 || trailer > AES_BLOCK_BYTES || size < AES_BLOCK_BYTES || size % AES_BLOCK_BYTES != 0) {
            throw new GeneralSecurityException();
        }
        final var digest = MessageDigest.getInstance("SHA-256");
        final var passBytes = password.getBytes(UTF_8);
        digest.update(passBytes);
        Arrays.fill(passBytes, (byte) 0);
        digest.update(bytes, 0, LEGACY_SALT_BYTES);
        final var keyAndIv = digest.digest();
        try {
            final var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(keyAndIv, 0, AES_BLOCK_BYTES, "AES"),
                    new IvParameterSpec(keyAndIv, AES_BLOCK_BYTES, AES_BLOCK_BYTES));
            return new String(cipher.doFinal(bytes, offset, size), UTF_8);
        } finally {
            Arrays.fill(keyAndIv, (byte) 0);
        }
    }

    // Maven 4's Plexus Sec Dispatcher envelope: IV, salt, GCM data including a 128-bit tag.
    private static String decryptModern(final String payload, final String source)
            throws IOException, GeneralSecurityException {
        final var bytes = Base64.getDecoder().decode(payload);
        final var offset = IV_BYTES + MODERN_SALT_BYTES;
        if (bytes.length < offset + TAG_BYTES) {
            throw new GeneralSecurityException();
        }
        final var password = readSource(source).toCharArray();
        final var spec = new PBEKeySpec(password, Arrays.copyOfRange(bytes, IV_BYTES, offset), 310_000, 256);
        Arrays.fill(password, '\0');
        try {
            final var key =
                    SecretKeyFactory.getInstance(PBKDF2).generateSecret(spec).getEncoded();
            try {
                final var cipher = Cipher.getInstance(AES_GCM);
                cipher.init(
                        Cipher.DECRYPT_MODE,
                        new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(TAG_BYTES * 8, bytes, 0, IV_BYTES));
                return new String(cipher.doFinal(bytes, offset, bytes.length - offset), UTF_8);
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } finally {
            spec.clearPassword();
        }
    }
}
