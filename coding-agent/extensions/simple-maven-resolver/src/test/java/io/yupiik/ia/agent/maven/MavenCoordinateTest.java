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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;

class MavenCoordinateTest {
    @Test
    void acceptsAndEncodesNamesWithoutAnAsciiWhitelist() {
        final var relative = MavenCoordinate.artifactPath("org.ex\u00e4mple:+guide#2:1.0+build");
        assertEquals("org/ex\u00e4mple/+guide#2/1.0+build/+guide#2-1.0+build.jar", relative);
        assertEquals(
                "https://repo.example/maven/org/ex%C3%A4mple/+guide%232/1.0+build/+guide%232-1.0+build.jar",
                MavenCoordinate.resolve(URI.create("https://repo.example/maven/"), relative)
                        .toASCIIString());
    }

    @Test
    void onlyGroupDotsExpandToPathSegments() {
        assertEquals(
                "org/example/a..b/1..2+build/a..b-1..2+build.jar",
                MavenCoordinate.artifactPath("org.example:a..b:1..2+build"));
    }

    @Test
    void rejectsPathEscapesAndNonExactVersions() {
        for (final var gav : List.of(
                "org..example:a:1",
                ".org:a:1",
                "org.:a:1",
                "org:.:1",
                "org:..:1",
                "org:a:..",
                "org:a/b:1",
                "org:a\\b:1",
                "org:a:%2f",
                "org:a:1\n2",
                "org:a:1 ",
                "org:a b:1",
                "org:a:snapshot",
                "org:a:[1,2)",
                "org:a:1-SNAPSHOT")) {
            assertThrows(IllegalArgumentException.class, () -> MavenCoordinate.artifactPath(gav), gav);
        }
    }
}
