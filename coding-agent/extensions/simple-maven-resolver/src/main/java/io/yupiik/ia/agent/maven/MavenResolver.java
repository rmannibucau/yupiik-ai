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

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.jar.JarFile;

/** Resolves exact JARs without consulting Maven metadata or POMs. */
@ApplicationScoped
public class MavenResolver {
    private final Path localRepository;
    private final List<Repository> repositories;
    private final String settingsXml;
    private final long maxDownloadBytes;
    private final HttpClient client;
    private final MavenCipherer cipherer;

    /** Fusion proxy constructor; the active instance is created with the injected dependencies. */
    protected MavenResolver() {
        this.localRepository = null;
        this.repositories = null;
        this.settingsXml = null;
        this.maxDownloadBytes = 0;
        this.client = null;
        this.cipherer = null;
    }

    /** For standalone callers; the client remains caller-owned. */
    public MavenResolver(final MavenConfiguration configuration, final HttpClient client) {
        this(configuration, client, new MavenCipherer());
    }

    public MavenResolver(
            final MavenConfiguration configuration, final HttpClient client, final MavenCipherer cipherer) {
        this.client = Objects.requireNonNull(client, "client");
        this.cipherer = Objects.requireNonNull(cipherer, "cipherer");
        final var local = Objects.requireNonNull(configuration.localRepository(), "localRepository");
        if (local.isBlank()) {
            throw new IllegalArgumentException("Local Maven repository must not be blank");
        }
        localRepository = Path.of(local).toAbsolutePath().normalize();
        settingsXml = configuration.settingsXml();
        maxDownloadBytes = configuration.maxDownloadBytes();
        final var ids = new HashSet<String>();
        repositories = configuration.repositories().stream()
                .map(value -> {
                    final var id = value.id();
                    if (id != null && (id.isBlank() || !ids.add(id))) {
                        throw new IllegalArgumentException("Blank or duplicate Maven repository ID");
                    }
                    return new Repository(
                            value, repositoryUri(value.url()), prefixes(value.includes()), prefixes(value.excludes()));
                })
                .toList();
    }

    /** @throws NoSuchFileException if the exact JAR is not in the local repository */
    public Path local(final String gav) throws IOException {
        final var artifact = localRepository.resolve(MavenCoordinate.artifactPath(gav));
        if (!Files.isRegularFile(artifact)) {
            throw new NoSuchFileException(artifact.toString());
        }
        return artifact;
    }

    /** Resolves locally first, then tries the configured repositories in order. */
    public Path resolve(final String gav) throws IOException, InterruptedException {
        final var relative = MavenCoordinate.artifactPath(gav);
        final var artifact = localRepository.resolve(relative);
        if (Files.isRegularFile(artifact)) {
            return artifact;
        }
        final var missing = new NoSuchFileException(artifact.toString(), null, "Cannot resolve " + gav);
        MavenSettings settings = null;
        for (final var repository : repositories) {
            if (!repository.accepts(relative)) {
                continue;
            }
            final var config = repository.config();
            try {
                if (config.id() != null && settings == null) {
                    settings = MavenSettings.read(settingsXml, cipherer);
                }
                final var uri = MavenCoordinate.resolve(repository.base(), relative);
                final var request = HttpRequest.newBuilder(uri).GET();
                final var authenticated = config.id() != null && settings.authenticate(config.id(), request);
                config.headers().forEach((name, value) -> {
                    if (name.toLowerCase(Locale.ROOT).startsWith("proxy-") || "host".equalsIgnoreCase(name)) {
                        throw new IllegalArgumentException("Invalid Maven repository header");
                    }
                    request.setHeader(name, value);
                });
                final var cleartext =
                        (authenticated || !config.headers().isEmpty()) && "http".equalsIgnoreCase(uri.getScheme());
                if (cleartext && !config.allowCredentialsOverHttp()) {
                    throw new IOException("Maven credentials require HTTPS unless allowCredentialsOverHttp is enabled");
                }
                download(request.build(), artifact);
                return artifact;
            } catch (final IOException failure) {
                missing.addSuppressed(failure);
            } catch (final IllegalArgumentException failure) {
                // Request validation can include a rejected header value in the exception.
                missing.addSuppressed(new IOException("Invalid Maven repository request"));
            }
        }
        throw missing;
    }

    private void download(final HttpRequest request, final Path artifact) throws IOException, InterruptedException {
        Files.createDirectories(artifact.getParent());
        final var temporary = Files.createTempFile(artifact.getParent(), ".download-", ".part");
        try {
            final int status;
            try {
                status = client.send(
                                request,
                                info -> info.statusCode() == 200
                                        ? BodySubscribers.limiting(BodySubscribers.ofFile(temporary), maxDownloadBytes)
                                        : BodySubscribers.<Path>replacing(null))
                        .statusCode();
            } catch (final IOException failure) {
                // Transport failures can contain server-controlled text.
                throw new IOException("Maven repository request failed");
            }
            if (status != 200) {
                throw new IOException("HTTP " + status + " resolving Maven artifact");
            }
            try (final var jar = new JarFile(temporary.toFile(), false)) {
                // Opening the archive validates its central directory without inflating entries.
            } catch (final IOException failure) {
                throw new IOException("Downloaded Maven artifact is not a readable JAR");
            }
            Files.move(temporary, artifact, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static URI repositoryUri(final String value) {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (final IllegalArgumentException failure) {
            throw new IllegalArgumentException("Expected an HTTP(S) Maven repository base URL");
        }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected an HTTP(S) Maven repository base URL");
        }
        final var ascii = uri.toASCIIString();
        return URI.create(ascii.endsWith("/") ? ascii : ascii + '/');
    }

    private static List<String> prefixes(final List<String> prefixes) {
        return prefixes.stream()
                .map(raw -> {
                    final var prefix = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
                    final var segments = new ArrayList<String>();
                    for (final var segment : prefix.split("/", -1)) {
                        if (segment.isBlank() || segment.equals("..") || segment.contains("\\")) {
                            throw new IllegalArgumentException("Expected relative Maven repository path prefix");
                        }
                        if (!segment.equals(".")) {
                            segments.add(segment);
                        }
                    }
                    return String.join("/", segments);
                })
                .toList();
    }

    private record Repository(
            MavenConfiguration.Repository config, URI base, List<String> includes, List<String> excludes) {
        boolean accepts(final String path) {
            return (includes.isEmpty() || includes.stream().anyMatch(prefix -> matches(path, prefix)))
                    && excludes.stream().noneMatch(prefix -> matches(path, prefix));
        }

        private static boolean matches(final String path, final String prefix) {
            return prefix.isEmpty() || path.equals(prefix) || path.startsWith(prefix + '/');
        }
    }
}
