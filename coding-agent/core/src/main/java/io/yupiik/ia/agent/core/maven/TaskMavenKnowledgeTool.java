/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.maven;

import io.yupiik.ia.agent.core.codegraph.TaskWorkspaceReads;
import io.yupiik.ia.agent.core.sandbox.TaskSandboxPolicy;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.Schemas;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.maven.knowledge.Gav;
import io.yupiik.maven.knowledge.write.KnowledgeWriter;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

/** Read pre-generated Maven knowledge for direct, literal dependencies of the task workspace. */
public final class TaskMavenKnowledgeTool implements EmbeddedTool {
    public static final String NAME = "maven_knowledge_content";
    private static final Path REPOSITORY = Path.of(".m2", "repository");
    private static final int MAX_POM_BYTES = 256 * 1024;
    private static final int MAX_CONTENT_BYTES = 32 * 1024;
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*");
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

    private final TaskSandboxPolicy policy;

    public TaskMavenKnowledgeTool(final TaskSandboxPolicy policy) {
        this.policy = policy;
    }

    @Override
    public String name() {
        return NAME;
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
    public String description(final Path workdir) {
        return "Read pre-generated Maven knowledge from the task workspace for a literal direct dependency of pom.xml.";
    }

    @Override
    public Map<String, Object> schema() {
        return Schemas.object(
                Map.of(
                        "gav",
                                Schemas.str(
                                        "Literal groupId:artifactId:version declared directly in the workspace pom.xml."),
                        "file", Schemas.str("Optional sidecar short name, such as api. Defaults to index.")),
                "gav");
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        final var reads = new TaskWorkspaceReads(policy, context, NAME);
        final var gav = coordinate(args.get("gav"));
        final var file = args.getOrDefault("file", "index");
        if (gav == null
                || !(file instanceof String shortName)
                || !PART.matcher(shortName).matches()) {
            return ToolResult.error("A literal Maven coordinate and an optional sidecar short name are required");
        }
        try {
            if (!declares(reads.read(Path.of("pom.xml"), MAX_POM_BYTES), gav)) {
                return ToolResult.error("Coordinate is not a literal direct dependency of the task pom.xml");
            }
            final var writer = new KnowledgeWriter(REPOSITORY);
            final var result = reads.read(writer.sibling(gav, shortName), MAX_CONTENT_BYTES);
            reads.checkActive();
            return ToolResult.ok(result);
        } catch (final IOException | XMLStreamException | SecurityException unavailable) {
            return ToolResult.error("Task Maven knowledge is not available in the readable workspace");
        }
    }

    private static Gav coordinate(final Object raw) {
        if (!(raw instanceof String coordinate) || coordinate.length() > 384) {
            return null;
        }
        final var parts = coordinate.split(":", -1);
        if (parts.length != 3
                || !GROUP.matcher(parts[0]).matches()
                || !PART.matcher(parts[1]).matches()
                || !PART.matcher(parts[2]).matches()) {
            return null;
        }
        return new Gav(parts[0], parts[1], parts[2]);
    }

    /** Only project/dependencies/dependency is accepted. No effective POM, interpolation, or external resolution. */
    private static boolean declares(final String pom, final Gav gav) throws XMLStreamException {
        final var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        final var reader = factory.createXMLStreamReader(new StringReader(pom));
        try {
            final var path = new String[4];
            final var elements = new String[3];
            int depth = 0;
            boolean found = false;
            boolean duplicate = false;
            while (reader.hasNext()) {
                final int event = reader.next();
                if (event == XMLStreamConstants.DTD) {
                    throw new XMLStreamException("DOCTYPE is not accepted");
                } else if (event == XMLStreamConstants.START_ELEMENT) {
                    if (depth < path.length) {
                        path[depth] = reader.getLocalName();
                    }
                    depth++;
                    if (depth == 3 && directDependency(path)) {
                        Arrays.fill(elements, null);
                        duplicate = false;
                    } else if (depth == 4 && directDependency(path)) {
                        final int slot =
                                switch (path[3]) {
                                    case "groupId" -> 0;
                                    case "artifactId" -> 1;
                                    case "version" -> 2;
                                    default -> -1;
                                };
                        if (slot != -1) {
                            duplicate |= elements[slot] != null;
                            elements[slot] = reader.getElementText().strip();
                            depth--;
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (depth == 3 && directDependency(path) && !duplicate) {
                        found |= gav.groupId().equals(elements[0])
                                && gav.artifactId().equals(elements[1])
                                && gav.version().equals(elements[2]);
                    }
                    depth--;
                }
            }
            return found;
        } finally {
            reader.close();
        }
    }

    private static boolean directDependency(final String[] path) {
        return "project".equals(path[0]) && "dependencies".equals(path[1]) && "dependency".equals(path[2]);
    }
}
