/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.task;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.ia.agent.bestie.report.ReportStylesheets;
import io.yupiik.ia.agent.bestie.runtime.TaskSecretReferences;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure structural/reference validation. Backend qualification and current authorization belong to admission. */
public class TaskValidationService {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern EXACT_MODEL_REF =
            Pattern.compile("\\$[A-Za-z0-9][A-Za-z0-9_.-]{0,127}/[A-Za-z0-9][A-Za-z0-9_.:/@+~-]{0,191}");
    private static final Set<String> KINDS = Set.of("skill", "instruction", "memory");
    public static final int MAX_REFERENCES = 256;
    public static final int MAX_INPUTS = 256;
    public static final int MAX_TEXT_BYTES = 65536;
    public static final int MAX_REPORT_STYLESHEETS = 8;
    private static final int MAX_REPORT_STYLESHEET_CHARS = 4096;

    public ValidatedTask validate(
            final String id,
            final TaskDefinition definition,
            final Map<String, TaskDefinition.Value> values,
            final Bindings bindings) {
        identifier(id, "task");
        require(definition != null && bindings != null && values != null, "task/bindings/inputs");
        final var task = definition.withDefaultLimits();
        require(
                Set.of("definition", "admission", "admitted")
                        .contains(bindings.phase() == null ? "" : bindings.phase()),
                "phase");
        text(task.name(), 1024, "name");
        text(task.prompt(), MAX_TEXT_BYTES, "prompt");
        reference(task.agent(), bindings.agents(), "agent");
        reference(task.project(), bindings.projects(), "project");
        reference(task.executionPolicy(), bindings.executionPolicies(), "executionPolicy");
        identifier(task.project(), "project");
        identifier(task.executionPolicy(), "executionPolicy");
        require(Set.of("PLAN", "BUILD").contains(task.mode() == null ? "" : task.mode()), "mode");
        if (task.workspace() != null) {
            text(task.workspace().path(), 4096, "workspace.path");
        }
        if (task.modelRef() != null) {
            reference(task.modelRef(), bindings.modelRefs(), "modelRef");
        }
        final var compaction = task.compactionModelRef();
        if (compaction != null && !compaction.isBlank()) {
            require(isExactModelRef(compaction), "compactionModelRef");
            reference(compaction, bindings.modelRefs(), "compactionModelRef");
        }
        if (task.fallbackModelRefs() != null) {
            bounded(task.fallbackModelRefs(), MAX_REFERENCES, "fallbackModelRefs");
            require(
                    Set.copyOf(task.fallbackModelRefs()).size()
                            == task.fallbackModelRefs().size(),
                    "fallbackModelRefs duplicate");
            task.fallbackModelRefs().forEach(it -> reference(it, bindings.modelRefs(), "fallbackModelRefs"));
        }
        validateLimits(task.limits());
        validateContinuation(task.continuation(), task.limits());
        if (Boolean.TRUE.equals(task.independentRuns())) {
            final var reasons = task.independentRunsIneligibilityReasons(id.equals(bindings.privateProjectTask()));
            if (!reasons.isEmpty()) {
                throw new ValidationException("invalid-definition", "independentRuns", reasons);
            }
        }
        require(task.recovery().onUnconfirmedEffects() != null, "recovery.onUnconfirmedEffects");
        if (task.reports() != null) {
            require(
                    !Boolean.TRUE.equals(task.reports().required())
                            || Boolean.TRUE.equals(task.reports().enabled()),
                    "reports.required");
            if (task.reports().maxReportBytes() != null) {
                positive(task.reports().maxReportBytes(), "reports.maxReportBytes");
                require(
                        task.reports().maxReportBytes() <= task.limits().maxArtifactBytes(),
                        "reports artifact ceiling");
            }
            if (task.reports().retention() != null) {
                duration(task.reports().retention(), "reports.retention");
            }
            validateReportStylesheets(task.reports().stylesheets());
        }
        if (task.delivery() != null) {
            require("agent-inbox".equals(task.delivery().type()), "delivery.type");
        }
        if (task.conflicts() != null) {
            bounded(task.conflicts(), MAX_REFERENCES, "conflicts");
            task.conflicts().forEach(it -> reference(it, bindings.conflicts(), "conflicts"));
        }
        if (task.restrictions() != null) {
            identifiers(task.restrictions().tools(), "restrictions.tools");
            identifiers(task.restrictions().integrations(), "restrictions.integrations");
            identifiers(task.restrictions().credentials(), "restrictions.credentials");
            final var environment = task.restrictions().environment();
            if (environment != null) {
                // A grammar/destination check only: no owner catalog or vault access during definition parsing.
                final var destinations = new LinkedHashMap<String, Set<String>>();
                environment.forEach((key, value) -> destinations
                        .computeIfAbsent(TaskSecretReferences.name(value), ignored -> new HashSet<>())
                        .add(key));
                TaskSecretReferences.select(environment, destinations);
            }
            final var filesystem = task.restrictions().filesystem();
            if (filesystem != null) {
                literalRules(filesystem.allowRead(), "restrictions.filesystem.allowRead");
                literalRules(filesystem.allowWrite(), "restrictions.filesystem.allowWrite");
                literalRules(filesystem.denyRead(), "restrictions.filesystem.denyRead");
                literalRules(filesystem.denyWrite(), "restrictions.filesystem.denyWrite");
            }
            final var network = task.restrictions().network();
            if (network != null) {
                literalRules(network.allowedDomains(), "restrictions.network.allowedDomains");
            }
        }
        validateEnrichment(
                task.enrichment(),
                task.restrictions() == null ? null : task.restrictions().tools());
        final var normalized = normalizeKnowledge(task);
        final var warnings = new ArrayList<Warning>();
        if (isExactModelRef(compaction)
                && isExactModelRef(task.modelRef())
                && !compaction
                        .substring(0, compaction.indexOf('/'))
                        .equals(task.modelRef().substring(0, task.modelRef().indexOf('/')))) {
            warnings.add(new Warning("model", "compactionModelRef", "cross-provider-compaction"));
        }
        warnings.addAll(validateKnowledgeReferences(normalized, bindings));
        validateKnowledge(task.knowledge(), bindings);
        final var resolved = validateInputs(task.inputs(), values);
        return new ValidatedTask(task, normalized, resolved, warnings);
    }

    /** Recheck a validated task's references against a new availability observation. */
    public List<Warning> validateKnowledgeReferences(
            final List<TaskDefinition.Reference> references, final Bindings bindings) {
        final var warnings = new ArrayList<Warning>();
        for (final var ref : references) {
            final var actual = bindings.knowledge().get(ref.id());
            if (actual != null && !ref.kind().equals(actual.kind())) {
                throw invalid("knowledge.references.kind");
            }
            final var unavailable = actual == null ? "missing" : actual.availability();
            require(
                    Set.of("available", "missing", "excluded", "incompatible", "revoked")
                            .contains(unavailable),
                    "knowledge availability");
            if (!"available".equals(unavailable)) {
                final var code =
                        switch (unavailable) {
                            case "incompatible" -> "incompatible-knowledge";
                            case "revoked" -> bindings.phase().equals("admitted") ? "revoked" : "not-ready";
                            default -> bindings.phase().equals("definition") ? "invalid-definition" : "not-ready";
                        };
                // Purge/revocation of an admitted pin is never bypassed through optionality.
                if (ref.required() || ("admitted".equals(bindings.phase()) && "revoked".equals(unavailable))) {
                    throw new ValidationException(code, "knowledge.references");
                }
                warnings.add(new Warning(ref.kind(), ref.id(), code));
            }
        }
        return List.copyOf(warnings);
    }

    public static boolean isExactModelRef(final String value) {
        return value != null && EXACT_MODEL_REF.matcher(value).matches();
    }

    /** Neither an opt-in nor a tool name alone confers access. The ordinary trusted ceilings also apply. */
    public static void validateEnrichment(final TaskDefinition.Enrichment enrichment, final List<String> tools) {
        for (final var name : List.of(TaskDefinition.Enrichment.GRAPH_TOOL, TaskDefinition.Enrichment.MAVEN_TOOL)) {
            require(
                    TaskDefinition.Enrichment.permits(enrichment, name) == (tools != null && tools.contains(name)),
                    "enrichment must match restrictions.tools: " + name);
        }
    }

    private void literalRules(final List<String> rules, final String field) {
        if (rules != null) {
            bounded(rules, MAX_REFERENCES, field);
            require(new HashSet<>(rules).size() == rules.size(), field + " duplicate");
            for (final var rule : rules) {
                text(rule, 4096, field);
                require(
                        rule.chars().noneMatch(character -> character == 0 || character == '\r' || character == '\n'),
                        field);
            }
        }
    }

    public List<TaskDefinition.Reference> normalizeKnowledge(final TaskDefinition task) {
        final var refs = new LinkedHashMap<String, TaskDefinition.Reference>();
        addLegacy(refs, task.skills(), "skill");
        addLegacy(refs, task.instructions(), "instruction");
        final var explicit = task.knowledge() == null ? null : task.knowledge().references();
        if (explicit != null) {
            bounded(explicit, MAX_REFERENCES, "knowledge.references");
            final var seen = new HashSet<String>();
            for (final var ref : explicit) {
                require(
                        ref != null && KINDS.contains(ref.kind() == null ? "" : ref.kind()),
                        "knowledge.references.kind");
                identifier(ref.id(), "knowledge.references.id");
                require(seen.add(ref.id()), "knowledge.references duplicate");
                final var previous = refs.get(ref.id());
                require(
                        previous == null || previous.kind().equals(ref.kind()),
                        "knowledge.references conflicting kind");
                refs.put(
                        ref.id(),
                        new TaskDefinition.Reference(ref.kind(), ref.id(), !Boolean.FALSE.equals(ref.required())));
            }
        }
        bounded(refs.values(), MAX_REFERENCES, "normalized knowledge.references");
        return List.copyOf(refs.values());
    }

    private void addLegacy(
            final Map<String, TaskDefinition.Reference> refs, final List<String> ids, final String kind) {
        if (ids == null) {
            return;
        }
        bounded(ids, MAX_REFERENCES, kind);
        for (final var id : ids) {
            identifier(id, kind);
            final var previous = refs.putIfAbsent(id, new TaskDefinition.Reference(kind, id, true));
            require(previous == null, "duplicate/conflicting legacy reference");
        }
    }

    private void validateKnowledge(final TaskDefinition.Knowledge knowledge, final Bindings bindings) {
        if (knowledge == null) {
            return;
        }
        if (knowledge.scopes() != null) {
            bounded(knowledge.scopes(), MAX_REFERENCES, "knowledge.scopes");
            require(Set.copyOf(knowledge.scopes()).size() == knowledge.scopes().size(), "knowledge.scopes duplicate");
            for (final var scope : knowledge.scopes()) {
                if ("owner-global".equals(scope.kind())) {
                    require(scope.id() == null, "owner-global.id");
                } else {
                    require("project".equals(scope.kind()), "knowledge.scopes.kind");
                    reference(scope.id(), bindings.projects(), "knowledge.scopes.id");
                }
            }
        }
        if (knowledge.providerExceptions() != null) {
            bounded(knowledge.providerExceptions(), MAX_REFERENCES, "knowledge.providerExceptions");
            for (final var exception : knowledge.providerExceptions()) {
                reference(exception.sourceId(), bindings.sources(), "sourceId");
                final var revision = bindings.dataPolicyRevisions().get(exception.policyId());
                require(revision != null && revision.equals(exception.policyRevision()), "policyRevision");
                require(exception.allowedModelRefs() != null, "allowedModelRefs");
                bounded(exception.allowedModelRefs(), MAX_REFERENCES, "allowedModelRefs");
                exception.allowedModelRefs().forEach(it -> reference(it, bindings.modelRefs(), "allowedModelRefs"));
            }
        }
    }

    public Map<String, TaskDefinition.Value> validateInputs(
            final Map<String, TaskDefinition.Input> definitions, final Map<String, TaskDefinition.Value> supplied) {
        require(supplied != null, "inputs");
        final var schema = definitions == null ? Map.<String, TaskDefinition.Input>of() : definitions;
        bounded(schema.values(), MAX_INPUTS, "inputs");
        require(schema.keySet().containsAll(supplied.keySet()), "undeclared input");
        final var resolved = new LinkedHashMap<String, TaskDefinition.Value>();
        for (final var entry : schema.entrySet()) {
            identifier(entry.getKey(), "input name");
            final var definition = entry.getValue();
            require(
                    definition != null
                            && Set.of("string", "integer", "boolean")
                                    .contains(definition.type() == null ? "" : definition.type()),
                    "input.type");
            if ("string".equals(definition.type())) {
                require(
                        definition.maxBytes() != null
                                && definition.maxBytes() > 0
                                && definition.maxBytes() <= MAX_TEXT_BYTES
                                && definition.minimum() == null
                                && definition.maximum() == null,
                        "input string bounds");
            } else if ("integer".equals(definition.type())) {
                require(
                        definition.minimum() != null
                                && definition.maximum() != null
                                && definition.minimum() <= definition.maximum()
                                && definition.maxBytes() == null,
                        "input integer bounds");
            } else {
                require(
                        definition.maxBytes() == null && definition.minimum() == null && definition.maximum() == null,
                        "input boolean bounds");
            }
            if (definition.defaultValue() != null) {
                validateValue(definition, definition.defaultValue());
            }
            final var value =
                    supplied.containsKey(entry.getKey()) ? supplied.get(entry.getKey()) : definition.defaultValue();
            require(value != null || !Boolean.TRUE.equals(definition.required()), "required input");
            if (value != null) {
                validateValue(definition, value);
                resolved.put(entry.getKey(), value);
            } else {
                require(!supplied.containsKey(entry.getKey()), "null input");
            }
        }
        return Map.copyOf(resolved);
    }

    private void validateValue(final TaskDefinition.Input input, final TaskDefinition.Value value) {
        require(input.type().equals(value.type()), "input value type");
        switch (input.type()) {
            case "string" ->
                require(
                        value.stringValue() != null
                                && value.integerValue() == null
                                && value.booleanValue() == null
                                && value.stringValue().getBytes(StandardCharsets.UTF_8).length <= input.maxBytes(),
                        "input string value");
            case "integer" ->
                require(
                        value.stringValue() == null
                                && value.booleanValue() == null
                                && value.integerValue() != null
                                && value.integerValue() >= input.minimum()
                                && value.integerValue() <= input.maximum(),
                        "input integer value");
            case "boolean" ->
                require(
                        value.stringValue() == null && value.integerValue() == null && value.booleanValue() != null,
                        "input boolean value");
            default -> throw invalid("input type");
        }
    }

    public void validateLimits(final TaskDefinition.Limits limits) {
        validateEffectiveLimits(TaskDefinition.Limits.forTask(limits));
    }

    private void validateEffectiveLimits(final TaskDefinition.Limits limits) {
        require(limits != null, "limits");
        final var duration = duration(limits.maxDuration(), "maxDuration");
        if (limits.maxInvocationDuration() != null) {
            require(
                    duration(limits.maxInvocationDuration(), "maxInvocationDuration")
                                    .compareTo(duration)
                            <= 0,
                    "maxInvocationDuration");
        }
        if (limits.maxModelRoundsPerInvocation() != null) {
            positive(limits.maxModelRoundsPerInvocation(), "maxModelRoundsPerInvocation");
        }
        positive(limits.maxRequests(), "maxRequests");
        positive(limits.maxInputTokens(), "maxInputTokens");
        positive(limits.maxOutputTokens(), "maxOutputTokens");
        positive(limits.maxToolCalls(), "maxToolCalls");
        positive(limits.maxResultBytes(), "maxResultBytes");
        positive(limits.maxArtifactBytes(), "maxArtifactBytes");
    }

    public void validateContinuation(
            final TaskDefinition.Continuation continuation, final TaskDefinition.Limits limits) {
        if (continuation == null) {
            return;
        }
        positive(continuation.maxInvocations(), "maxInvocations");
        final var minimum = duration(continuation.minDelay(), "minDelay");
        final var lifetime = duration(TaskDefinition.Limits.forTask(limits).maxDuration(), "maxDuration");
        require(minimum.compareTo(lifetime) < 0, "minDelay");
        if (continuation.defaultDelay() != null) {
            final var delay = duration(continuation.defaultDelay(), "defaultDelay");
            require(delay.compareTo(minimum) >= 0 && delay.compareTo(lifetime) < 0, "defaultDelay");
        }
    }

    /** Compares integral limits without narrowing to int or converting token/byte budgets to floating point. */
    public void validateWithinCeiling(final TaskDefinition.Limits declared, final TaskDefinition.Limits ceiling) {
        final var requested = TaskDefinition.Limits.forTask(declared);
        validateEffectiveLimits(requested);
        // A task default is not an owner policy ceiling. Keep the ceiling's existing omission semantics.
        validateEffectiveLimits(ceiling);
        require(
                duration(requested.maxDuration(), "maxDuration")
                                .compareTo(duration(ceiling.maxDuration(), "maxDuration"))
                        <= 0,
                "maxDuration ceiling");
        final var ceilingInvocation =
                ceiling.maxInvocationDuration() == null ? ceiling.maxDuration() : ceiling.maxInvocationDuration();
        require(
                duration(requested.maxInvocationDuration(), "maxInvocationDuration")
                                .compareTo(duration(ceilingInvocation, "maxInvocationDuration"))
                        <= 0,
                "maxInvocationDuration ceiling");
        require(requested.maxRequests() <= ceiling.maxRequests(), "maxRequests ceiling");
        require(requested.maxInputTokens() <= ceiling.maxInputTokens(), "maxInputTokens ceiling");
        require(requested.maxOutputTokens() <= ceiling.maxOutputTokens(), "maxOutputTokens ceiling");
        require(requested.maxToolCalls() <= ceiling.maxToolCalls(), "maxToolCalls ceiling");
        require(requested.maxResultBytes() <= ceiling.maxResultBytes(), "maxResultBytes ceiling");
        require(requested.maxArtifactBytes() <= ceiling.maxArtifactBytes(), "maxArtifactBytes ceiling");
        if (ceiling.maxModelRoundsPerInvocation() != null) {
            require(
                    requested.maxModelRoundsPerInvocation() <= ceiling.maxModelRoundsPerInvocation(),
                    "maxModelRoundsPerInvocation ceiling");
        }
    }

    public static void validateReportStylesheets(final Map<String, TaskDefinition.Reports.Stylesheet> stylesheets) {
        if (stylesheets == null) {
            return;
        }
        require(stylesheets.size() <= MAX_REPORT_STYLESHEETS, "reports.stylesheets");
        stylesheets.forEach((url, stylesheet) -> {
            require(ReportStylesheets.validUrl(url), "reports.stylesheets.url");
            require(
                    stylesheet != null
                            && stylesheet.css() != null
                            && stylesheet.css().length() <= MAX_REPORT_STYLESHEET_CHARS,
                    "reports.stylesheets.css");
            final var sanitized = ReportStylesheets.sanitize(stylesheet.css());
            require(sanitized != null && !sanitized.isEmpty(), "reports.stylesheets.css");
        });
    }

    public void validateReportCeiling(
            final TaskDefinition.Reports requested,
            final boolean supported,
            final long maxReportBytes,
            final String maxAge) {
        if (requested == null) {
            return;
        }
        require(!Boolean.TRUE.equals(requested.enabled()) || supported, "reports unavailable");
        require(
                requested.maxReportBytes() == null
                        || (requested.maxReportBytes() > 0 && requested.maxReportBytes() <= maxReportBytes),
                "reports.maxReportBytes ceiling");
        if (requested.retention() != null) {
            require(
                    duration(requested.retention(), "reports.retention").compareTo(duration(maxAge, "retention.maxAge"))
                            <= 0,
                    "reports.retention ceiling");
        }
    }

    public static Duration duration(final String value, final String field) {
        try {
            require(value != null && value.length() <= 64 && value.startsWith("P"), field);
            final var parsed = Duration.parse(value);
            require(!parsed.isNegative() && !parsed.isZero(), field);
            return parsed;
        } catch (final ArithmeticException | DateTimeException ex) {
            throw invalid(field);
        }
    }

    public static void identifier(final String value, final String field) {
        require(value != null && ID.matcher(value).matches(), field);
    }

    public static void text(final String value, final int maxBytes, final String field) {
        require(value != null && !value.isBlank() && value.getBytes(StandardCharsets.UTF_8).length <= maxBytes, field);
    }

    private static void identifiers(final List<String> values, final String field) {
        if (values != null) {
            bounded(values, MAX_REFERENCES, field);
            values.forEach(it -> identifier(it, field));
        }
    }

    private static void reference(final String id, final Set<String> available, final String field) {
        text(id, 256, field);
        require(available.contains(id), field);
    }

    private static void positive(final Long value, final String field) {
        require(value != null && value > 0, field);
    }

    private static void bounded(final Collection<?> values, final int max, final String field) {
        require(values.size() <= max, field);
    }

    public static void require(final boolean condition, final String field) {
        if (!condition) {
            throw invalid(field);
        }
    }

    private static ValidationException invalid(final String field) {
        return new ValidationException("invalid-definition", field);
    }

    public static class ValidationException extends IllegalArgumentException {
        private final String code;
        private final String field;
        private final List<String> reasons;

        public ValidationException(final String code, final String field) {
            this(code, field, List.of());
        }

        private ValidationException(final String code, final String field, final List<String> reasons) {
            super(code + ": " + field
                    + (reasons.isEmpty() ? "" : " (incompatible with " + String.join(", ", reasons) + ")"));
            this.code = code;
            this.field = field;
            this.reasons = List.copyOf(reasons);
        }

        public List<String> reasons() {
            return reasons;
        }

        public String code() {
            return code;
        }

        public String field() {
            return field;
        }
    }

    @JsonModel
    public record KnowledgeItem(String kind, String availability) {}

    /** Resolved local catalog metadata only; never includes content or secrets. phase is definition/admission/admitted. */
    @JsonModel
    public record Bindings(
            Set<String> agents,
            Set<String> projects,
            Set<String> executionPolicies,
            Set<String> modelRefs,
            Set<String> conflicts,
            Set<String> sources,
            Map<String, String> dataPolicyRevisions,
            Map<String, KnowledgeItem> knowledge,
            String phase,
            String privateProjectTask) {
        public Bindings(
                final Set<String> agents,
                final Set<String> projects,
                final Set<String> executionPolicies,
                final Set<String> modelRefs,
                final Set<String> conflicts,
                final Set<String> sources,
                final Map<String, String> dataPolicyRevisions,
                final Map<String, KnowledgeItem> knowledge,
                final String phase) {
            this(
                    agents,
                    projects,
                    executionPolicies,
                    modelRefs,
                    conflicts,
                    sources,
                    dataPolicyRevisions,
                    knowledge,
                    phase,
                    null);
        }

        public Bindings withPrivateProjectTask(final String taskId) {
            return new Bindings(
                    agents,
                    projects,
                    executionPolicies,
                    modelRefs,
                    conflicts,
                    sources,
                    dataPolicyRevisions,
                    knowledge,
                    phase,
                    taskId);
        }

        public Bindings {
            agents = Set.copyOf(agents);
            projects = Set.copyOf(projects);
            executionPolicies = Set.copyOf(executionPolicies);
            modelRefs = Set.copyOf(modelRefs);
            conflicts = Set.copyOf(conflicts);
            sources = Set.copyOf(sources);
            dataPolicyRevisions = Map.copyOf(dataPolicyRevisions);
            knowledge = Map.copyOf(knowledge);
        }
    }

    @JsonModel
    public record Warning(String kind, String id, String code) {}

    @JsonModel
    public record ValidatedTask(
            TaskDefinition definition,
            List<TaskDefinition.Reference> references,
            Map<String, TaskDefinition.Value> inputs,
            List<Warning> warnings) {
        public ValidatedTask {
            references = List.copyOf(references);
            inputs = Map.copyOf(inputs);
            warnings = List.copyOf(warnings);
        }
    }
}
