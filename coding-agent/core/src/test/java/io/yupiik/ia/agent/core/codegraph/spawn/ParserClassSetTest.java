/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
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
package io.yupiik.ia.agent.core.codegraph.spawn;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class ParserClassSetTest {

    @Test
    void fingerprintReportsTheMissingResource() {
        final var missing = "io/yupiik/ia/agent/core/io/StandardStreamsProducer.class";
        final var failure = assertThrows(
                IOException.class,
                () -> ParserClassSet.fingerprint(
                        path -> missing.equals(path) ? null : ParserClassSet.resourceStream(path)));
        assertEquals("Missing bundled parser class resource: '" + missing + "'", failure.getMessage());
    }

    @Test
    void derivesClassFileMajorFromBundledBytesWithoutHardcoding() {
        // read the real parser class bytes (as native would from the embedded resources) - no spawn, no constant.
        final var major = ParserClassSet.classFileMajor(ParserClassSet::resourceStream);
        final var feature = ParserClassSet.requiredFeatureVersion(ParserClassSet::resourceStream);
        // major 52 = Java 8 ... 69 = Java 25: feature = major - 44.
        assertEquals(major - 44, feature, "feature level is class-file major - 44");
        // modern parser bytecode; at minimum a Java 17+ JDK is expected today, so the floor is sane:
        assertTrue(major >= 61, "parser bytecode must be Java 17 or newer (really the build target)");
        // and the floor must be Java 17+ (feature >= 17), whatever the build target is.
        assertTrue(feature >= 17, "parser bytecode feature level must be at least 17");
    }
}
