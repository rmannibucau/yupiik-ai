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
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

/**
 * Configuration of the spawned-JVM Java parser (native image only, when no in-process javac is
 * available): which JDK to fork and which JVM options to pass to that child process.
 */
@JsonModel
public record JavacConfiguration(
        @Property(
                defaultValue = "\"\"",
                documentation =
                        "Java launcher or JDK home used by the native binary to run the Java source parser. Leave blank to search "
                                + "`JAVA_HOME`, `PATH`, Maven toolchains, and common install directories. An explicit JDK must support the "
                                + "parser's compiled Java version; if it cannot load the parser, Java indexing is disabled.")
        String jdkHome,

        @Property(
                documentation =
                        "Override the project's Java source version, for example `21` or `25`, when choosing a parser JDK. Unset uses "
                                + "project detection from `.sdkmanrc`, `.java-version`, or Maven compiler settings. The selected JDK must also be "
                                + "new enough to run the parser itself.")
        Integer jdkFeature,

        @Property(
                defaultValue = "java.util.List.of(\"-XX:+UseSerialGC\", \"-XX:TieredStopAtLevel=1\", \"-Xshare:auto\")",
                documentation =
                        "JVM startup options for the Java parser process. Defaults to `-XX:+UseSerialGC`, `-XX:TieredStopAtLevel=1`, "
                                + "and `-Xshare:auto`. A nonempty list replaces all defaults.")
        List<String> javacOptions) {

    public static final List<String> DEFAULT_JAVAC_OPTIONS =
            List.of("-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xshare:auto");

    /** The effective JVM options for the child: the configured list, or the safe defaults when null/empty. */
    public List<String> effectiveJavacOptions() {
        return javacOptions == null || javacOptions.isEmpty() ? DEFAULT_JAVAC_OPTIONS : javacOptions;
    }
}
