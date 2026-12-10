/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.codegraph;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import io.yupiik.codegraph.index.CodeGraphIndexWriter;
import io.yupiik.ia.agent.core.codegraph.index.CodeGraphIndex;
import io.yupiik.ia.agent.core.codegraph.index.GraphToIndex;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** A task-only graph: on-demand, Java syntax only, with no background work or persisted index. */
public final class TaskCodeResolveTool implements EmbeddedTool {
    public static final String NAME = "code_resolve";
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_DEPTH = 24;
    private static final int MAX_FILE_BYTES = 256 * 1024;
    private static final int MAX_SOURCE_BYTES = 2 * 1024 * 1024;
    private static final Set<String> IGNORED = Set.of("build", "target", "dist", "node_modules", "generated-sources");

    private final TaskSandboxPolicy policy;

    public TaskCodeResolveTool(final TaskSandboxPolicy policy) {
        this.policy = policy;
    }

    public static boolean supported() {
        return new JavaGraphParser().available();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description(final Path workdir) {
        return "Resolve structural relations in readable Java source in this task workspace. No build or model runs.";
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.READ;
    }

    @Override
    public boolean readonly() {
        return true;
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "symbol", Schemas.str("Fully qualified symbol name (or unique suffix)."),
                        "relation",
                                Schemas.str(
                                        "implements, extends, callers, callees or uses. Default: implements+extends."),
                        "depth", Schemas.intProp("Maximum relation depth (0 is unlimited)."),
                        "max", Schemas.intProp("Maximum results, up to 100.")),
                "symbol");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        final var reads = new TaskWorkspaceReads(policy, context, NAME);
        final var parser = new JavaGraphParser();
        if (!parser.available()) {
            return ToolResult.error("Task structural graph requires an in-process JDK compiler");
        }
        if (!(args.get("symbol") instanceof String symbol) || symbol.isBlank() || symbol.length() > 1024) {
            return ToolResult.error("A bounded symbol name is required");
        }
        try {
            final var scan = new Scan(reads, policy.workspace());
            reads.atDirectory(policy.workspace(), dir -> {
                scan.collect(dir, policy.workspace(), 0);
                return null;
            });
            final var symbols = new ArrayList<GraphModel.Symbol>();
            final var edges = new ArrayList<GraphModel.Edge>();
            parser.parseSources(scan.sources).entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> {
                        reads.checkActive();
                        for (final var s : entry.getValue().symbols()) {
                            symbols.add(new GraphModel.Symbol(
                                    s.fqn(),
                                    s.kind(),
                                    entry.getKey().toString(),
                                    s.startLine(),
                                    s.endLine(),
                                    s.signature()));
                        }
                        edges.addAll(entry.getValue().edges());
                    });
            final var store = new GraphStore(symbols, edges, Map.of(), 0);
            final var result = CodeResolveTool.resolveTaskGraph(
                    args, CodeGraphIndex.load(CodeGraphIndexWriter.toBytes(GraphToIndex.toIndex(store))));
            reads.checkActive();
            return result;
        } catch (final ScanLimit limit) {
            return ToolResult.error("Task workspace exceeds structural graph scan limits");
        } catch (final IOException | SecurityException unavailable) {
            return ToolResult.error("Task graph could not read the workspace");
        }
    }

    private static final class Scan {
        private final Map<Path, String> sources = new TreeMap<>();
        private final TaskWorkspaceReads reads;
        private final Path workspace;
        private int entries;
        private long bytes;

        private Scan(final TaskWorkspaceReads reads, final Path workspace) {
            this.reads = reads;
            this.workspace = workspace;
        }

        private void collect(final SecureDirectoryStream<Path> directory, final Path path, final int depth)
                throws IOException {
            if (depth > MAX_DEPTH) {
                throw new ScanLimit();
            }
            for (final var entry : directory) {
                reads.checkActive();
                if (++entries > MAX_ENTRIES) {
                    throw new ScanLimit();
                }
                final var name = entry.getFileName();
                final var text = name.toString();
                if (text.startsWith(".") || IGNORED.contains(text)) {
                    continue;
                }
                final var file = path.resolve(name);
                try {
                    reads.requireRead(file);
                    final var attrs = directory
                            .getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS)
                            .readAttributes();
                    if (attrs.isDirectory()) {
                        try (final var child = directory.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                            collect(child, file, depth + 1);
                        }
                    } else if (attrs.isRegularFile() && text.endsWith(".java") && attrs.size() <= MAX_FILE_BYTES) {
                        final var source = reads.read(directory, file, MAX_FILE_BYTES);
                        bytes += Math.max(attrs.size(), source.length() * 2L);
                        if (bytes > MAX_SOURCE_BYTES) {
                            throw new ScanLimit();
                        }
                        sources.put(workspace.relativize(file), source);
                    }
                } catch (final IOException | SecurityException denied) {
                    // A narrower filesystem ceiling, unsupported entry or concurrent removal is not a source.
                }
            }
        }
    }

    private static final class ScanLimit extends RuntimeException {}
}
