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
import java.util.ArrayList;
import java.util.List;

@JsonModel
public record StructuralCodeGraphConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Index project symbols and links such as method calls for source lookups. On by default. Java indexing requires "
                                + "a JDK, not just a Java runtime.")
        boolean enabled,

        @Property(
                defaultValue = "false",
                documentation =
                        "Ask a model to add concept summaries to the source index. Off by default. Uses the main provider unless the "
                                + "connection or model settings below override it.")
        boolean enrich,

        @Property(
                documentation =
                        "Base URL for the provider that generates concept summaries. Unset uses the main provider URL.")
        String baseUrl,

        @Property(
                documentation =
                        "API key for the provider that generates concept summaries. Unset uses the main provider key.")
        String apiKey,

        @Property(documentation = "Model ID used to generate concept summaries. Unset uses the main model.")
        String model,

        @Property(
                defaultValue = "5242880L",
                documentation =
                        "Maximum source file size to index, in bytes. Defaults to 5,242,880 (5 MiB). Larger files are skipped.")
        long maxFileBytes,

        @Property(
                defaultValue = "java.util.List.of(\"java\")",
                documentation =
                        "File extensions to index, without the leading dot. Defaults to `java`. A registered parser must support the "
                                + "extension.")
        List<String> languageExtensions,

        @Property(
                defaultValue = "\".yca/generated/graph\"",
                documentation =
                        "Directory for generated index files, relative to the working directory. Defaults to `.yca/generated/graph`. "
                                + "YCA can rebuild these files; do not commit them.")
        String storeDir,

        @Property(
                defaultValue = "true",
                documentation =
                        "Save a binary symbol index (`index.bin`) and query it instead of loading the whole graph into memory. On by "
                                + "default. YCA updates the index as files or dependencies change.")
        boolean indexEnabled,

        @Property(
                defaultValue = "true",
                documentation =
                        "Read the binary index through a read-only memory map. On by default to reduce memory use for large projects.")
        boolean indexMemoryMap,

        @Property(
                defaultValue = "true",
                documentation =
                        "Generate searchable Markdown files with symbols and relationships, mirroring the project source layout. On by "
                                + "default. If `enrich` is on, YCA also adds background model summaries.")
        boolean docs,

        @Property(
                defaultValue = "false",
                documentation =
                        "Generate a summary and key excerpt for each symbol. Off by default and requires `enrich`. YCA reuses the "
                                + "result for symbols whose bodies have not changed.")
        boolean deep,

        @Property(
                defaultValue = "false",
                documentation =
                        "Skip checking for source changes before answering each index query. Off by default, so YCA checks for changes "
                                + "on each query. This is equivalent to Graft's `GRAFT_NO_REFRESH=1`.")
        boolean noRefresh,

        @Property(
                defaultValue = "true",
                documentation =
                        "Monitor the project for external edits, such as IDE saves or branch switches, and re-index affected files. On "
                                + "by default where filesystem watching is supported.")
        boolean watch,

        @Property(
                defaultValue = "10000L",
                documentation =
                        "Milliseconds to group rapid edits into one indexing pass for parsers that start a separate Java process. "
                                + "Defaults to 10,000 (10 seconds). Smaller values show edits sooner at the cost of more parser starts. The "
                                + "in-process Java parser ignores this setting.")
        long batchRefreshDebounceMillis,

        @Property(
                defaultValue =
                        "java.util.List.of(\".yca/**\", \"target/**\", \"build/**\", \".git/**\", \".idea/**\", \"node_modules/**\", \"dist/**\", \"generated-sources/**\", \"**/*.class\", \"**/*.jar\")",
                documentation =
                        "Project-relative patterns for files and directories to skip during indexing and freshness checks. A directory "
                                + "match excludes everything under it. Defaults skip build output and tool metadata and are combined with the "
                                + "project root's `.gitignore`.")
        List<String> ignoreGlobs,

        @Property(
                documentation =
                        "JDK selection and startup options for the Java parser process used by the native binary.")
        JavacConfiguration javac) {

    public static final List<String> DEFAULT_IGNORE_GLOBS = List.of(
            ".yca/**",
            "target/**",
            "build/**",
            ".git/**",
            ".idea/**",
            "node_modules/**",
            "dist/**",
            "generated-sources/**",
            "**/*.class",
            "**/*.jar");

    public String resolvedStoreDir(final String workingDir) {
        final var value = storeDir == null || storeDir.isBlank() ? ".yca/generated/graph" : storeDir;
        return workingDir + "/" + value;
    }

    /** The effective ignore list: built-in defaults merged with any config-supplied globs (config wins, appended). */
    public List<String> effectiveIgnoreGlobs() {
        if (ignoreGlobs == null || ignoreGlobs.isEmpty()) {
            return DEFAULT_IGNORE_GLOBS;
        }
        final var merged = new ArrayList<>(DEFAULT_IGNORE_GLOBS);
        merged.addAll(ignoreGlobs);
        return merged;
    }
}
