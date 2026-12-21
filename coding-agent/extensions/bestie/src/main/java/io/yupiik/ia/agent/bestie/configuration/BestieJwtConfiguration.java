/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;

/** Global policy shared by all Bestie web listeners. */
public record BestieJwtConfiguration(
        String issuer,
        Algorithm algorithm,
        Duration accessLifetime,
        Duration refreshLifetime,
        boolean stateless,
        String privateKeyFile) {
    private static final String PATH = "bestie.jwt";
    // Keep these as compile-time constants so Fusion's @Property defaults can use them too.
    static final String DEFAULT_ISSUER = "bestie";
    static final String DEFAULT_ALGORITHM_NAME = "RS256";
    static final String DEFAULT_ACCESS_LIFETIME_ISO = "PT1H";
    static final String DEFAULT_REFRESH_LIFETIME_ISO = "P7D";
    static final boolean DEFAULT_STATELESS = true;
    static final String DEFAULT_PRIVATE_KEY_FILE = "";

    public static final Duration DEFAULT_ACCESS_LIFETIME = Duration.parse(DEFAULT_ACCESS_LIFETIME_ISO);
    private static final Duration DEFAULT_REFRESH_LIFETIME = Duration.parse(DEFAULT_REFRESH_LIFETIME_ISO);

    public enum Algorithm {
        @Property(documentation = "RSA with SHA-256 (default).")
        RS256,
        @Property(documentation = "RSA with SHA-384.")
        RS384,
        @Property(documentation = "RSA with SHA-512.")
        RS512;

        public static Algorithm fromConfigurationString(final String value) {
            try {
                return valueOf(value);
            } catch (final IllegalArgumentException invalid) {
                throw invalidAlgorithm();
            }
        }
    }

    public BestieJwtConfiguration() {
        this(
                DEFAULT_ISSUER,
                Algorithm.valueOf(DEFAULT_ALGORITHM_NAME),
                DEFAULT_ACCESS_LIFETIME,
                DEFAULT_REFRESH_LIFETIME);
    }

    public BestieJwtConfiguration(
            final String issuer,
            final Algorithm algorithm,
            final Duration accessLifetime,
            final Duration refreshLifetime) {
        this(issuer, algorithm, accessLifetime, refreshLifetime, DEFAULT_STATELESS, DEFAULT_PRIVATE_KEY_FILE);
    }

    public BestieJwtConfiguration {
        if (issuer == null
                || issuer.isEmpty()
                || issuer.codePoints()
                        .anyMatch(c ->
                                Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c))) {
            throw new IllegalArgumentException(PATH + ".issuer must be nonempty and contain no whitespace or controls");
        }
        if (algorithm == null) {
            throw invalidAlgorithm();
        }
        requireLifetime("accessLifetime", accessLifetime);
        requireLifetime("refreshLifetime", refreshLifetime);
        requirePrivateKeyFile(privateKeyFile);
    }

    static BestieJwtConfiguration bind(final BestieConfigurationDeclarations.Jwt jwt) {
        return new BestieJwtConfiguration(
                jwt.issuer(),
                jwt.algorithm(),
                duration("accessLifetime", jwt.accessLifetime()),
                duration("refreshLifetime", jwt.refreshLifetime()),
                jwt.stateless(),
                jwt.privateKeyFile());
    }

    private static void requirePrivateKeyFile(final String path) {
        try {
            if (path != null && (path.isEmpty() || Path.of(path).isAbsolute())) {
                return;
            }
        } catch (final InvalidPathException invalid) {
            // Do not echo the configured value in diagnostics.
        }
        throw new IllegalArgumentException(PATH + ".privateKeyFile must be empty or an absolute path");
    }

    private static Duration duration(final String key, final String value) {
        try {
            return Duration.parse(value);
        } catch (final DateTimeParseException | ArithmeticException invalid) {
            throw new IllegalArgumentException(PATH + '.' + key + " must be an ISO-8601 duration");
        }
    }

    private static void requireLifetime(final String key, final Duration duration) {
        // JWT expiry uses epoch seconds; fractional durations would be silently rounded. Bound the
        // magnitude to the duration range representable in milliseconds, well inside the Instant range.
        if (duration == null
                || duration.getSeconds() <= 0
                || duration.getNano() != 0
                || duration.getSeconds() > Long.MAX_VALUE / 1_000) {
            throw new IllegalArgumentException(
                    PATH + '.' + key + " must be a positive, in-range whole-second duration");
        }
    }

    private static IllegalArgumentException invalidAlgorithm() {
        return new IllegalArgumentException(PATH + ".algorithm must be RS256, RS384, or RS512");
    }
}
