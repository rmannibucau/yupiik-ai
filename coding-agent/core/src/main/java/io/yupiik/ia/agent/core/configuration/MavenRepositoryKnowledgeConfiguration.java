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

/**
 * Configuration for the embedded maven-repository-knowledge tool / slash command inside yca. Mirrors the
 * knowledge pipeline settings; the embedded tool maps this onto {@link io.yupiik.maven.knowledge.config.KnowledgeConfig}.
 */
@JsonModel
public record MavenRepositoryKnowledgeConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Enable Maven dependency knowledge tools and commands, and allow loading dependency skills at session start "
                                + "when configured. On by default.")
        boolean enabled,

        @Property(
                defaultValue = "\"~/.m2/repository\"",
                documentation = "Local repository to index. Defaults to `~/.m2/repository`.")
        String localRepository,

        @Property(
                defaultValue = "4",
                documentation = "Maximum Maven artifacts to process at the same time. Defaults to 4.")
        int concurrency,

        @Property(
                defaultValue = "256",
                documentation =
                        "Maximum Maven artifacts (group ID, artifact ID, version) per model request. Defaults to 256. Larger batches "
                                + "can reduce the number of requests but increase the size of each reply.")
        int batchSize,

        @Property(
                defaultValue = "-1",
                documentation =
                        "Input character limit per batch for identifying dependency entry points. `-1` (default) sizes batches from the "
                                + "model's context and output budgets, leaving room for overhead. Use a positive number for a fixed character "
                                + "limit.")
        int maxBatchChars,

        @Property(
                defaultValue = "1048576",
                documentation =
                        "Maximum characters of extracted source or Javadoc content to keep per artifact. Despite the property name, "
                                + "this limit is measured in characters. Defaults to 1,048,576; `0` or less removes the cap.")
        int maxContentBytes,

        @Property(
                defaultValue = "0",
                documentation =
                        "Maximum total characters acquired in one indexing run. When reached, the remaining artifacts are reported as "
                                + "skipped. `0` (default) means unlimited.")
        int runContentBudget,

        @Property(
                defaultValue = "true",
                documentation = "Write a `-skills.md` manifest for remote use for each artifact. On by default.")
        boolean remoteManifest,

        @Property(
                defaultValue = "false",
                documentation =
                        "Regenerate existing dependency knowledge even for artifact versions YCA would normally skip. Off by default.")
        boolean force,

        @Property(
                defaultValue = "false",
                documentation =
                        "Load dependency skills listed in `-skills.md` manifests for the project's main artifacts at session start. Off "
                                + "by default. When on, loading runs in the background unless `synchronous` is enabled.")
        boolean skillsAtSessionStart,

        @Property(
                defaultValue = "false",
                documentation =
                        "Ask a model to write a `SKILL.md` file for each artifact when a model is available. Off by default. YCA checks "
                                + "the result and discards invalid skill files.")
        boolean useLlm,

        @Property(defaultValue = "500", documentation = "Maximum source files scanned per artifact. Defaults to 500.")
        int maxSourceFiles,

        @Property(
                defaultValue = "65536",
                documentation =
                        "Maximum characters retained per source file. Defaults to 65,536. Longer files are truncated.")
        int maxSourceFileChars,

        @Property(
                defaultValue = "500",
                documentation = "Maximum Javadoc class pages rendered per artifact. Defaults to 500.")
        int maxJavadocPages,

        @Property(
                defaultValue = "32768",
                documentation =
                        "Maximum characters included in the session prompt per dependency knowledge index file. Defaults to 32,768. "
                                + "Larger indexes are shortened with a marker; referenced files can still be opened on demand. `0` or less "
                                + "removes the cap.")
        int maxSessionSkillChars,

        @Property(
                defaultValue = "false",
                documentation =
                        "Wait for dependency skill loading to finish before accepting the first prompt. Off by default, so startup "
                                + "loading, if enabled, happens in the background. Useful when a test or benchmark needs all skills ready first.")
        boolean synchronous,

        @Property(
                defaultValue = "true",
                documentation =
                        "Use binary indexes (`-codegraph.bin`) beside the dependency knowledge files for symbol lookups. On by default. "
                                + "Turn off to search `-knowledge-index.md` instead.")
        boolean codegraphIndexEnabled,

        @Property(
                defaultValue = "134217728L",
                documentation =
                        "Maximum mapped bytes held in the dependency symbol index cache. Defaults to 134,217,728 (128 MiB). The least "
                                + "recently used indexes are removed first; `0` or less removes the cap.")
        long codegraphIndexCacheBytes) {}
