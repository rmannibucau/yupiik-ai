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

import java.net.URI;
import java.net.URISyntaxException;

/** An exact release coordinate safe to turn into a relative repository path. */
public final class MavenCoordinate {
    private MavenCoordinate() {}

    public static void validate(final String gav) {
        validatedParts(gav);
    }

    public static String artifactPath(final String gav) {
        final var parts = validatedParts(gav);
        return parts[0].replace('.', '/') + '/' + parts[1] + '/' + parts[2] + '/' + parts[1] + '-' + parts[2] + ".jar";
    }

    private static String[] validatedParts(final String gav) {
        final var parts = gav == null ? new String[0] : gav.split(":", -1);
        if (parts.length != 3
                || !safe(parts[0])
                || !safe(parts[1])
                || !safe(parts[2])
                || parts[0].startsWith(".")
                || parts[0].endsWith(".")
                || parts[0].contains("..")
                || "SNAPSHOT".equalsIgnoreCase(parts[2])
                || "LATEST".equalsIgnoreCase(parts[2])
                || "RELEASE".equalsIgnoreCase(parts[2])
                || parts[2].regionMatches(true, parts[2].length() - 9, "-SNAPSHOT", 0, 9)
                || parts[2].contains("[")
                || parts[2].contains("]")
                || parts[2].contains("(")
                || parts[2].contains(")")
                || parts[2].contains(",")) {
            throw new IllegalArgumentException(
                    "Expected exact Maven groupId:artifactId:version with safe path components");
        }
        return parts;
    }

    public static URI resolve(final URI repository, final String artifactPath) {
        try {
            return repository.resolve(new URI(null, null, artifactPath, null));
        } catch (final URISyntaxException e) {
            throw new IllegalArgumentException("Invalid Maven artifact path", e);
        }
    }

    private static boolean safe(final String part) {
        return !part.isEmpty()
                && !part.equals(".")
                && !part.equals("..")
                && !part.contains("/")
                && !part.contains("\\")
                && !part.contains("%")
                && part.codePoints()
                        .noneMatch(c ->
                                Character.isISOControl(c) || Character.isWhitespace(c) || Character.isSpaceChar(c));
    }
}
