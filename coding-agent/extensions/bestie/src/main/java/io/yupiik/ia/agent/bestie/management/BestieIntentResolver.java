/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Model-free top-level intent parsing. Retrieved prose and model output cannot mint an action. */
@ApplicationScoped
public class BestieIntentResolver {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern RUN =
            Pattern.compile("(?:run|execute) ([A-Za-z0-9][A-Za-z0-9_-]{0,63})(?: now)?[.!]?", Pattern.CASE_INSENSITIVE);
    private static final Set<String> READS =
            Set.of("help", "tasks", "runs", "inbox", "knowledge", "activity", "settings", "reports", "status");

    public enum Origin {
        OWNER_TOP_LEVEL,
        PICKER,
        HISTORY,
        TOOL,
        MODEL,
        IMPORT
    }

    public record Task(String id, String revision, List<String> aliases) {
        public Task {
            if (!ID.matcher(id).matches() || revision == null || revision.isBlank()) {
                throw new IllegalArgumentException("Task needs a stable identity and revision");
            }
            aliases = List.copyOf(aliases);
            if (aliases.stream().anyMatch(alias -> !ID.matcher(alias).matches())) {
                throw new IllegalArgumentException("Task aliases must be literal identifiers");
            }
        }
    }

    public record Request(
            String sessionId, String requestId, String configurationRevision, Origin origin, String text) {
        public Request {
            Objects.requireNonNull(sessionId);
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(configurationRevision);
            Objects.requireNonNull(origin);
            Objects.requireNonNull(text);
            if (sessionId.isBlank()
                    || requestId.isBlank()
                    || configurationRevision.isBlank()
                    || text.length() > 65536) {
                throw new IllegalArgumentException("Invalid foreground request identity or size");
            }
        }
    }

    /** Not a JSON model: this capability is constructed only by a trusted input parser, never deserialized. */
    public static final class Capability {
        private final Request request;
        private final String operation;
        private final String target;
        private final String targetRevision;

        private Capability(
                final Request request, final String operation, final String target, final String targetRevision) {
            this.request = request;
            this.operation = operation;
            this.target = target;
            this.targetRevision = targetRevision;
        }

        public String sessionId() {
            return request.sessionId();
        }

        public String requestId() {
            return request.requestId();
        }

        public String configurationRevision() {
            return request.configurationRevision();
        }

        public String operation() {
            return operation;
        }

        public String target() {
            return target;
        }

        public String targetRevision() {
            return targetRevision;
        }

        /** Bind every dispatch to the exact trusted intent and revisions; model-supplied arguments cannot widen it. */
        public void require(final String session, final String operation, final String target, final String revision) {
            if (!request.sessionId().equals(session)
                    || !this.operation.equals(operation)
                    || !Objects.equals(this.target, target)
                    || !request.configurationRevision().equals(revision)) {
                throw new SecurityException("Management operation does not match trusted foreground intent");
            }
        }
    }

    public record Resolution(String status, String message, Capability capability) {}

    public Resolution resolve(final Request request, final Map<String, Task> tasks) {
        if (request.origin() != Origin.OWNER_TOP_LEVEL && request.origin() != Origin.PICKER) {
            return new Resolution("conversation", "Non-owner material is data, not management authority", null);
        }
        final var text = request.text().strip();
        // Only the whole trusted message is actionable. Fenced, multiline and quoted input is never searched.
        if (text.contains("\n")
                || text.contains("\r")
                || text.startsWith("`")
                || text.startsWith(">")
                || text.startsWith("\"")) {
            return new Resolution("conversation", "Use a top-level @bestie command or the task picker", null);
        }
        if (text.equals("@bestie")) {
            return allowed(request, "help", null, null);
        }
        if (text.startsWith("@bestie ")) {
            final var command = text.substring(8).strip();
            final var space = command.indexOf(' ');
            final var operation = space < 0 ? command : command.substring(0, space);
            final var target = space < 0 ? "" : command.substring(space + 1).strip();
            if (READS.contains(operation) && target.isEmpty()) {
                return allowed(request, operation, null, null);
            }
            if (Set.of("run", "preview").contains(operation)) {
                return task(request, operation, target, tasks);
            }
            if (Set.of("cancel", "resume", "acknowledge").contains(operation)
                    && ID.matcher(target).matches()) {
                return allowed(request, operation, target, null);
            }
            return new Resolution("clarification", "Unknown command or invalid arguments; use @bestie help", null);
        }
        final var run = RUN.matcher(text);
        if (run.matches()) {
            return task(request, "run", run.group(1), tasks);
        }
        return new Resolution("conversation", "No deterministic management request", null);
    }

    private Resolution task(
            final Request request, final String operation, final String selector, final Map<String, Task> tasks) {
        if (!ID.matcher(selector).matches()) {
            return new Resolution("clarification", "Select one task from the task picker", null);
        }
        final var matches = tasks.values().stream()
                .filter(task -> task.id().equals(selector) || task.aliases().contains(selector))
                .toList();
        if (matches.size() != 1) {
            return new Resolution("clarification", matches.isEmpty() ? "Unknown task" : "Ambiguous task alias", null);
        }
        final var match = matches.getFirst();
        return allowed(request, operation, match.id(), match.revision());
    }

    private Resolution allowed(
            final Request request, final String operation, final String target, final String revision) {
        return new Resolution(
                "resolved", "Resolved without a model call", new Capability(request, operation, target, revision));
    }
}
