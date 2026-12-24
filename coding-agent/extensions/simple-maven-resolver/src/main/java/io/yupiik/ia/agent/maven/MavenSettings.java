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
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA;
import static javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** The credential-only subset of the trusted user settings file. */
final class MavenSettings {
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^{}]+)}");
    private static final Set<String> UNSAFE_HEADERS = Set.of(
            "host",
            "connection",
            "content-length",
            "transfer-encoding",
            "upgrade",
            "expect",
            "proxy-authorization",
            "proxy-connection");

    private final List<Element> servers;
    private final Path settingsPath;
    private final MavenCipherer cipherer;
    private final String settingsSecurityXml;

    private MavenSettings(
            final List<Element> servers,
            final Path settingsPath,
            final MavenCipherer cipherer,
            final String settingsSecurityXml) {
        this.servers = servers;
        this.settingsPath = settingsPath;
        this.cipherer = cipherer;
        this.settingsSecurityXml = settingsSecurityXml;
    }

    static MavenSettings read(final String location, final MavenCipherer cipherer) throws IOException {
        return read(location, cipherer, null);
    }

    /** A null legacy security location uses the system property or the sibling file. */
    static MavenSettings read(final String location, final MavenCipherer cipherer, final String settingsSecurityXml)
            throws IOException {
        if (location.isBlank()) {
            throw new IOException("Maven settings.xml path must not be blank");
        }
        try {
            final var path = Path.of(location).toAbsolutePath();
            final var root = readXml(path, "settings");
            return new MavenSettings(children(child(root, "servers"), "server"), path, cipherer, settingsSecurityXml);
        } catch (final NoSuchFileException absent) {
            return new MavenSettings(List.of(), null, cipherer, settingsSecurityXml);
        } catch (final IOException | ParserConfigurationException | SAXException | IllegalArgumentException e) {
            throw new IOException("Cannot read Maven settings.xml");
        }
    }

    static Element readXml(final Path path, final String expectedRoot)
            throws IOException, ParserConfigurationException, SAXException {
        try (final var input = Files.newInputStream(path)) {
            final var factory = DocumentBuilderFactory.newDefaultNSInstance();
            factory.setFeature(FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            final var builder = factory.newDocumentBuilder();
            // Avoid the default parser diagnostic on stderr and never propagate raw XML diagnostics.
            builder.setErrorHandler(new DefaultHandler());
            final var root = builder.parse(input).getDocumentElement();
            if (!expectedRoot.equals(root.getLocalName())) {
                throw new IOException("Unexpected Maven XML document");
            }
            return root;
        }
    }

    boolean authenticate(final String id, final HttpRequest.Builder request) throws IOException {
        Element matched = null;
        for (final var server : servers) {
            if (id.equals(value(server, "id"))) {
                if (matched != null) {
                    throw new IOException("Duplicate server ID in Maven settings.xml");
                }
                matched = server;
            }
        }
        if (matched == null) {
            return false;
        }

        final var username = value(matched, "username");
        final var password = value(matched, "password");
        final var basic = username != null || password != null;
        if (basic) {
            if (username == null || username.isBlank() || username.contains(":") || password == null) {
                throw new IOException("Maven Basic authentication requires a username and password");
            }
            final var resolved = cipherer.resolvePassword(password, settingsPath, settingsSecurityXml);
            request.header(
                    "Authorization",
                    "Basic " + Base64.getEncoder().encodeToString((username + ':' + resolved).getBytes(UTF_8)));
        }

        final var headers = children(child(child(matched, "configuration"), "httpHeaders"), "property");
        for (final var property : headers) {
            final var name = value(property, "name");
            final var value = value(property, "value");
            if (name == null
                    || value == null
                    || UNSAFE_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                    || (basic && "Authorization".equalsIgnoreCase(name))) {
                throw new IOException("Invalid or conflicting Maven settings HTTP header");
            }
            request.header(name, value);
        }
        return basic || !headers.isEmpty();
    }

    private static String value(final Element parent, final String name) throws IOException {
        final var element = child(parent, name);
        if (element == null) {
            return null;
        }
        final var matcher = EXPRESSION.matcher(element.getTextContent().strip());
        final var result = new StringBuilder();
        while (matcher.find()) {
            final var key = matcher.group(1);
            final var replacement = key.startsWith("env.") ? System.getenv(key.substring(4)) : System.getProperty(key);
            if (replacement == null) {
                throw new IOException("Unresolved Maven settings expression");
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        return matcher.appendTail(result).toString();
    }

    static Element child(final Element parent, final String name) {
        final var children = children(parent, name);
        return children.isEmpty() ? null : children.getFirst();
    }

    static List<Element> children(final Element parent, final String name) {
        final var children = new ArrayList<Element>();
        if (parent != null) {
            for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element && name.equals(element.getLocalName())) {
                    children.add(element);
                }
            }
        }
        return children;
    }
}
