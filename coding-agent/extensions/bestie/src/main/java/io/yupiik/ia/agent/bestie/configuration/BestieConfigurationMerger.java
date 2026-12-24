/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.freeze;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.MAX_REPORT_STYLESHEETS;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.isExactModelRef;
import static io.yupiik.ia.agent.bestie.task.TaskValidationService.validateReportStylesheets;

import io.yupiik.ia.agent.bestie.configuration.BestieKnowledgeConfiguration.SkillJarRegistration;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Recovery;
import io.yupiik.ia.agent.bestie.task.TaskDefinition.Reports.Stylesheet;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Presence-based merge: typed YCA objects, provider IDs and complete Bestie definitions. */
public final class BestieConfigurationMerger {
    static final String SCHEMA_HINT = "$schema";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Map<String, String> REMOVALS = Map.of(
            "removeProviderIds",
            "provider.providers",
            "removeProjectIds",
            "bestie.projects",
            "removeExecutionPolicyIds",
            "bestie.executionPolicies",
            "removeTaskIds",
            "bestie.tasks",
            "removeAutomationIds",
            "bestie.automations",
            "removeDataPolicyIds",
            "bestie.dataPolicies",
            "removeLearningSourceIds",
            "bestie.learning.sources");
    private static final Set<String> BESTIE_KEYS = Set.of(
            "schemaVersion",
            "execution",
            "inheritance",
            "foreground",
            "projects",
            "executionPolicies",
            "credentialReferences",
            "customTools",
            "git",
            "tasks",
            "automations",
            "dataPolicies",
            "providerOverrides",
            "knowledge",
            "retention",
            "monitoring",
            "reports",
            "management",
            "jwt",
            "learning");
    // Only schema-owned objects merge. Opaque maps (headers, tool options, etc.) replace.
    private static final Set<String> OBJECTS = Set.of(
            "provider",
            "model",
            "llm",
            "compaction",
            "pruning",
            "compression",
            "memory",
            "todos",
            "optimize",
            "permissions",
            "sandbox",
            "sandbox.filesystem",
            "sandbox.network",
            "sandbox.environment",
            "sandbox.helper",
            "sandbox.linux",
            "sandbox.macos",
            "sandbox.windows",
            "mcp",
            "mavenRepositoryKnowledge",
            "structuralCodeGraph",
            "sessions",
            "skills",
            "httpClient",
            "tools",
            "subagents",
            "metrics",
            "slashcommands",
            "prompt",
            "labels",
            "logging",
            "hooks",
            "notifications",
            "secrets",
            "view",
            "provider.tuning",
            "provider.prompt",
            "provider.budget",
            "provider.providers.*.tuning",
            "provider.providers.*.prompt",
            "provider.providers.*.budget");

    public Map<String, Object> merge(final Map<String, Object> base, final Map<String, Object> overlay) {
        validate(base);
        validate(overlay);
        final var result = mergeObject(base, overlay, "");
        final var bestie = object(result.getOrDefault("bestie", Map.of()));
        final var removals = object(bestie.getOrDefault("inheritance", Map.of()));
        for (final var removal : removals.entrySet()) {
            final var path = REMOVALS.get(removal.getKey());
            final var ids = ids(removal.getValue(), path.equals("provider.providers") ? PROVIDER_ID : ID);
            if (path.equals("provider.providers")) {
                final var provider = new LinkedHashMap<>(object(result.getOrDefault("provider", Map.of())));
                final var providers = providers(provider.getOrDefault("providers", List.of()));
                for (final var id : ids) {
                    if (providers.remove(id) == null) {
                        throw new IllegalArgumentException("Unknown removed provider ID: " + id);
                    }
                }
                provider.put("providers", List.copyOf(providers.values()));
                result.put("provider", provider);
            } else {
                removeDefinitions(result, path.split("\\."), 0, ids);
            }
        }
        validateReferences(result);
        return object(freeze(result));
    }

    /** Projects typed settings without replaying removal markers or discarding unknown core fields. */
    public Map<String, Object> projectRuntime(final Map<String, Object> document, final Map<String, Object> runtime) {
        if (!Set.of("storageHome", "memory", "skills").containsAll(runtime.keySet())) {
            throw new IllegalArgumentException("Not a Bestie runtime projection");
        }
        return object(freeze(mergeObject(document, runtime, "")));
    }

    private static void validateReferences(final Map<String, Object> document) {
        final var provider = object(document.getOrDefault("provider", Map.of()));
        if (provider.get("defaultProvider") instanceof String id
                && provider.containsKey("providers")
                && !providers(provider.get("providers")).containsKey(id)) {
            throw new IllegalArgumentException("Unknown default provider ID");
        }
        final var bestie = object(document.getOrDefault("bestie", Map.of()));
        final var tasks = object(bestie.getOrDefault("tasks", Map.of()));
        skillJars(bestie).values().forEach(value -> {
            final var registration = object(value);
            if (!tasks.keySet().containsAll(ids(registration.getOrDefault("tasks", List.of())))) {
                throw new IllegalArgumentException("SkillsJar references an unknown Bestie task ID");
            }
        });
        for (final var definition : tasks.values()) {
            final var task = object(definition);
            reference(task, "project", object(bestie.getOrDefault("projects", Map.of())));
            reference(task, "executionPolicy", object(bestie.getOrDefault("executionPolicies", Map.of())));
            if (task.containsKey("conflicts")) {
                for (final var id : ids(task.get("conflicts"))) {
                    if (!tasks.containsKey(id)) {
                        throw new IllegalArgumentException("Unknown conflicting task ID");
                    }
                }
            }
        }
    }

    private static void reference(
            final Map<String, Object> definition, final String property, final Map<String, Object> definitions) {
        if (definition.containsKey(property)
                && (!(definition.get(property) instanceof String id) || !definitions.containsKey(id))) {
            throw new IllegalArgumentException("Unknown Bestie " + property + " reference");
        }
    }

    public void rejectProjectAuthority(final Map<String, Object> project) {
        // Fail closed: only inert metadata and these ordinary foreground settings are admitted. In particular provider
        // configuration (including dynamic header helpers/credentials), hooks, MCP, sandbox and storage
        // cannot be supplied by a repository. This list is not used for unattended execution.
        final var allowed =
                Set.of(SCHEMA_HINT, "$inherit", "model", "mode", "view", "labels", "resumeAliases", "maxLineLength");
        for (final var key : project.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(
                        "Project configuration cannot supply trusted Bestie settings: " + key);
            }
        }
    }

    public Map<String, Object> admitForeground(final Map<String, Object> base, final Map<String, Object> project) {
        rejectProjectAuthority(project);
        validate(base);
        validate(project);
        // References are checked after the trusted overlay has supplied its complete definitions.
        return object(freeze(mergeObject(base, project, "")));
    }

    private LinkedHashMap<String, Object> mergeObject(
            final Map<String, Object> base, final Map<String, Object> overlay, final String prefix) {
        final var result = new LinkedHashMap<>(base);
        if (prefix.isEmpty()) {
            // Editor hints belong to the source files, not to the merged runtime configuration.
            result.remove(SCHEMA_HINT);
        }
        for (final var entry : overlay.entrySet()) {
            final var key = entry.getKey();
            if (prefix.isEmpty() && SCHEMA_HINT.equals(key)) {
                continue;
            }
            final var path = prefix.isEmpty() ? key : prefix + '.' + key;
            final var value = entry.getValue();
            if (path.equals("provider.providers")) {
                final var merged = providers(result.getOrDefault(key, List.of()));
                providers(value)
                        .forEach((id, definition) -> merged.merge(
                                id,
                                definition,
                                (left, right) -> mergeObject(object(left), object(right), "provider.providers.*")));
                result.put(key, List.copyOf(merged.values()));
            } else if ((OBJECTS.contains(path)
                            || Set.of(
                                            "bestie",
                                            "bestie.execution",
                                            "bestie.execution.dailyLimits",
                                            "bestie.execution.https",
                                            "bestie.foreground",
                                            "bestie.customTools",
                                            "bestie.learning",
                                            "bestie.learning.limits",
                                            "bestie.knowledge",
                                            "bestie.retention",
                                            "bestie.monitoring",
                                            "bestie.reports",
                                            "bestie.reports.http",
                                            "bestie.management",
                                            "bestie.management.chat",
                                            "bestie.jwt",
                                            "bestie.inheritance",
                                            "bestie.projects",
                                            "bestie.executionPolicies",
                                            "bestie.tasks",
                                            "bestie.automations",
                                            "bestie.dataPolicies",
                                            "bestie.providerOverrides",
                                            "bestie.learning.sources")
                                    .contains(path))
                    && value instanceof Map<?, ?>) {
                result.put(key, mergeObject(object(result.getOrDefault(key, Map.of())), object(value), path));
            } else {
                // Lists, opaque YCA maps, and individual Bestie definitions replace; never union authority.
                result.put(key, value);
            }
        }
        return result;
    }

    private void validate(final Map<String, Object> document) {
        if (document.containsKey(SCHEMA_HINT) && !(document.get(SCHEMA_HINT) instanceof String)) {
            throw new IllegalArgumentException("$schema must be a string");
        }
        freeze(document);
        validateKeys(document, "");
        if (document.containsKey("provider")) {
            final var provider = object(document.get("provider"));
            if (provider.containsKey("providers")) {
                providers(provider.get("providers"));
            }
        }
        if (!document.containsKey("bestie")) {
            return;
        }
        final var bestie = object(document.get("bestie"));
        unknown(bestie, BESTIE_KEYS);
        // Validate even settings that are wholly overridden by the other layer.
        if (bestie.containsKey("management")) {
            BestieWebConfiguration.chat(bestie);
        }
        if (bestie.containsKey("jwt")) {
            BestieWebConfiguration.jwt(bestie);
        }
        if (bestie.containsKey("customTools")) {
            final var customTools = object(bestie.get("customTools"));
            unknown(customTools, Set.of("enabled"));
            if (customTools.containsKey("enabled") && !(customTools.get("enabled") instanceof Boolean)) {
                throw new IllegalArgumentException("customTools.enabled must be a boolean");
            }
        }
        if (bestie.containsKey("git")) {
            final var git = object(bestie.get("git"));
            unknown(git, Set.of("privateBridge", "grants"));
            definitions(git.getOrDefault("grants", Map.of()));
            object(git.getOrDefault("grants", Map.of())).values().forEach(value -> {
                final var grant = object(value);
                unknown(
                        grant,
                        Set.of(
                                "revision",
                                "enabled",
                                "alias",
                                "upstream",
                                "permission",
                                "anonymous",
                                "secret",
                                "authentication",
                                "publication"));
                if (grant.containsKey("publication")) {
                    unknown(
                            object(grant.get("publication")),
                            Set.of("ref", "allowPathPrefixes", "publications", "deadline", "receiverContract"));
                }
            });
        }
        if (bestie.containsKey("schemaVersion")
                && !"1".equals(bestie.get("schemaVersion").toString())) {
            throw new IllegalArgumentException("Unsupported Bestie schemaVersion");
        }
        if (bestie.containsKey("execution")) {
            final var execution = object(bestie.get("execution"));
            unknown(
                    execution,
                    Set.of("tempRoot", "dailyLimits", "money", "foregroundTools", "foregroundMode", "https"));
            if (execution.containsKey("https")) {
                final var https = object(execution.get("https"));
                unknown(https, Set.of("maxTimeoutSeconds", "maxResponseBytes"));
                // Check source shape before merging. Positivity is checked on the typed effective limits.
                https.forEach(BestieConfigurationMerger::validateHttpsInteger);
            }
            if (execution.containsKey("foregroundMode")
                    && (!(execution.get("foregroundMode") instanceof String mode)
                            || !Set.of("PLAN", "BUILD").contains(mode))) {
                throw new IllegalArgumentException("foregroundMode must be PLAN or BUILD");
            }
            shape(execution, "dailyLimits", Set.of("timezone", "maxRequests", "maxInputTokens", "maxOutputTokens"));
            if (execution.containsKey("dailyLimits")
                    && object(execution.get("dailyLimits")).values().stream().anyMatch(value -> value == null)) {
                throw new IllegalArgumentException("Daily task limit overrides cannot be null");
            }
            shape(execution, "money", Set.of("currency", "maxRunMicros", "maxDailyMicros", "routes"));
            if (execution.containsKey("money")) {
                final var money = object(execution.get("money"));
                if (money.containsKey("routes")) {
                    object(money.get("routes"))
                            .values()
                            .forEach(price -> unknown(
                                    object(price),
                                    Set.of(
                                            "providerFingerprint",
                                            "maximumMicrosPerToken",
                                            "validUntil",
                                            "qualification")));
                }
            }
            if (execution.containsKey("tempRoot") && !(execution.get("tempRoot") instanceof String)) {
                throw new IllegalArgumentException("tempRoot must be a string");
            }
        }
        if (bestie.containsKey("inheritance")) {
            final var inheritance = object(bestie.get("inheritance"));
            unknown(inheritance, REMOVALS.keySet());
            inheritance.forEach((key, value) -> ids(value, key.equals("removeProviderIds") ? PROVIDER_ID : ID));
        }
        for (final var name : List.of(
                "projects", "executionPolicies", "credentialReferences", "tasks", "automations", "dataPolicies")) {
            definitions(bestie.getOrDefault(name, Map.of()));
        }
        object(bestie.getOrDefault("providerOverrides", Map.of())).forEach((id, entry) -> {
            checkId(id, PROVIDER_ID);
            final var override = object(entry);
            unknown(override, Set.of("enforceCostBudget"));
            if (override.containsKey("enforceCostBudget") && !(override.get("enforceCostBudget") instanceof Boolean)) {
                throw new IllegalArgumentException("enforceCostBudget must be a boolean");
            }
        });
        object(bestie.getOrDefault("credentialReferences", Map.of()))
                .values()
                .forEach(reference -> unknown(
                        object(reference),
                        Set.of(
                                "revision",
                                "configurationKey",
                                "environment",
                                "trustMode",
                                "enabled",
                                "allowOutputDisclosure",
                                "allowedModelRefs",
                                "readUrl",
                                "exactArgv")));
        if (bestie.containsKey("learning")) {
            final var learning = object(bestie.get("learning"));
            unknown(
                    learning,
                    Set.of(
                            "sources",
                            "publication",
                            "modelRef",
                            "fallbackModelRefs",
                            "enabled",
                            "limits",
                            "idleGrace",
                            "budgetTimezone",
                            "requestPolicy",
                            "schedule"));
            definitions(learning.getOrDefault("sources", Map.of()));
        }
        validateSettingsShape(bestie);
    }

    /** Document shape and strict JSON types; cross-setting invariants are validated on typed records. */
    private void validateSettingsShape(final Map<String, Object> bestie) {
        object(bestie.getOrDefault("tasks", Map.of())).values().forEach(task -> {
            final var fields = object(task);
            compactionModelRef(fields);
            reportStylesheets(fields);
            if (fields.containsKey("independentRuns") && !(fields.get("independentRuns") instanceof Boolean)) {
                throw new IllegalArgumentException("Expected boolean independentRuns");
            }
            final var recovery = object(fields.getOrDefault("recovery", Map.of()));
            if (!Set.of("onUnconfirmedEffects").containsAll(recovery.keySet())
                    || (recovery.containsKey("onUnconfirmedEffects")
                            && !Recovery.valid(recovery.get("onUnconfirmedEffects")))) {
                throw new IllegalArgumentException(
                        "Expected recovery.onUnconfirmedEffects: allow-next-run or require-reconciliation");
            }
        });
        object(bestie.getOrDefault("automations", Map.of())).values().forEach(automation -> {
            if (object(automation).get("action") instanceof Map<?, ?> action) {
                compactionModelRef(action);
                reportStylesheets(action);
            }
        });
        shape(bestie, "foreground", Set.of("defaultProject", "dataPolicy", "allowCustomProjectDir"));
        final var foreground = object(bestie.getOrDefault("foreground", Map.of()));
        for (final var key : List.of("defaultProject", "dataPolicy")) {
            if (foreground.containsKey(key)) {
                if (!(foreground.get(key) instanceof String id)) {
                    throw new IllegalArgumentException("Bestie foreground." + key + " must be an ID");
                }
                checkId(id, ID);
            }
        }
        booleanField(foreground, "allowCustomProjectDir");
        for (final var value : object(bestie.getOrDefault("projects", Map.of())).values()) {
            final var project = object(value);
            unknown(project, Set.of("path", "foreground"));
            if (project.containsKey("path") && (!(project.get("path") instanceof String path) || path.isBlank())) {
                throw new IllegalArgumentException("Bestie project path must be a nonblank string");
            }
            booleanField(project, "foreground");
        }
        shape(bestie, "knowledge", Set.of("defaultDataPolicy", "skillJars"));
        final var skillJars = skillJars(bestie);
        definitions(skillJars);
        skillJars.values().forEach(value -> {
            final var registration = object(value);
            unknown(registration, Set.of("gav", "entry", "global", "tasks"));
            booleanField(registration, "global");
            if (!(registration.get("gav") instanceof String gav)
                    || !(registration.get("entry") instanceof String entry)) {
                throw new IllegalArgumentException("SkillsJar requires a Maven GAV and an exact skill file entry");
            }
            new SkillJarRegistration(
                    gav,
                    entry,
                    (Boolean) registration.get("global"),
                    ids(registration.getOrDefault("tasks", List.of())));
        });
        shape(bestie, "monitoring", Set.of("refreshInterval"));
        final var resources = Set.of("maxAge", "runs", "inbox", "sessions", "diagnostics", "proposals", "backups");
        shape(bestie, "retention", resources);
        final var retention = object(bestie.getOrDefault("retention", Map.of()));
        for (final var resource : resources) {
            if (!resource.equals("maxAge")) {
                shape(retention, resource, Set.of("maxAge", "maxCount", "maxBytes"));
            }
        }
        shape(
                bestie,
                "reports",
                Set.of(
                        "enabled",
                        "maxReportBytes",
                        "maxReportsPerRun",
                        "maxStoredBytes",
                        "maxStoredReports",
                        "retention",
                        "http"));
        final var reports = object(bestie.getOrDefault("reports", Map.of()));
        final var reportHttp = object(reports.getOrDefault("http", Map.of()));
        unknown(
                reportHttp,
                Set.of(
                        "enabled",
                        "host",
                        "port",
                        "maxFailedAuthChecksPerMinute",
                        "maxConcurrentAuthChecks",
                        "managementEnabled"));
        positiveReportAuthLimit(reportHttp, "maxFailedAuthChecksPerMinute");
        positiveReportAuthLimit(reportHttp, "maxConcurrentAuthChecks");
        final var learning = object(bestie.getOrDefault("learning", Map.of()));
        shape(learning, "schedule", Set.of("enabled", "trigger"));
        shape(
                object(learning.getOrDefault("schedule", Map.of())),
                "trigger",
                Set.of("type", "instant", "anchor", "interval", "time", "timezone", "weekdays", "expression"));
        // A request policy replaces as one reviewed unit; do not merge partial spending grants.
        shape(
                learning,
                "requestPolicy",
                Set.of(
                        "mode",
                        "providerId",
                        "model",
                        "endpoint",
                        "billing",
                        "allowHttp",
                        "maxRequestBytes",
                        "maxBatchSeconds",
                        "requestReservationMicros",
                        "maxBatchMicros",
                        "priceRevision",
                        "priceAssumptions",
                        "priceValidUntil"));
        shape(
                learning,
                "limits",
                Set.of(
                        "maxAttempts",
                        "maxInputTokens",
                        "maxOutputTokens",
                        "maxDailyAttempts",
                        "maxDailyInputTokens",
                        "maxDailyOutputTokens",
                        "maxDuration",
                        "maxScanBytes",
                        "maxScanDuration",
                        "maxDailyMicros",
                        "priceUpperBound"));
        shape(
                object(learning.getOrDefault("limits", Map.of())),
                "priceUpperBound",
                Set.of("modelRef", "providerFingerprint", "currency", "maximumMicrosPerToken", "validUntil"));
        for (final var source :
                object(learning.getOrDefault("sources", Map.of())).values()) {
            unknown(object(source), Set.of("path", "dataPolicy", "projects", "sessions"));
        }
        for (final var policy :
                object(bestie.getOrDefault("dataPolicies", Map.of())).values()) {
            unknown(object(policy), Set.of("allowedModelRefs"));
        }
    }

    private static void compactionModelRef(final Map<?, ?> definition) {
        final var value = definition.get("compactionModelRef");
        if (value != null && !(value instanceof String ref && (ref.isBlank() || isExactModelRef(ref)))) {
            throw new IllegalArgumentException(
                    "Bestie compactionModelRef must be blank or an exact $providerId/model reference");
        }
    }

    private static void reportStylesheets(final Map<?, ?> definition) {
        if (!(definition.get("reports") instanceof Map<?, ?> reports) || reports.get("stylesheets") == null) {
            return;
        }
        validateReportStylesheetApprovals(reports.get("stylesheets"));
    }

    static void validateReportStylesheetApprovals(final Object approvals) {
        if (!(approvals instanceof Map<?, ?> entries) || entries.size() > MAX_REPORT_STYLESHEETS) {
            throw new IllegalArgumentException(
                    "Bestie reports.stylesheets must be an object with at most eight entries");
        }
        final var stylesheets = new LinkedHashMap<String, Stylesheet>();
        entries.forEach((key, value) -> {
            if (!(key instanceof String url)) {
                throw new IllegalArgumentException("Bestie reports.stylesheets.url must be a string");
            }
            if (!(value instanceof Map<?, ?> stylesheet)
                    || stylesheet.keySet().stream().anyMatch(field -> !"css".equals(field) && !"auto".equals(field))
                    || !(stylesheet.get("css") instanceof String css)
                    || (stylesheet.containsKey("auto") && !(stylesheet.get("auto") instanceof Boolean))) {
                throw new IllegalArgumentException(
                        "Bestie reports.stylesheets entries require CSS and optional boolean auto");
            }
            stylesheets.put(url, new Stylesheet(css, (Boolean) stylesheet.get("auto")));
        });
        validateReportStylesheets(stylesheets);
    }

    private static void validateHttpsInteger(final String key, final Object value) {
        if (value instanceof Number number) {
            try {
                Integer.parseInt(number.toString());
                return;
            } catch (final NumberFormatException ignored) {
                // Fractional, not in integer notation, or outside the range of an int.
            }
        }
        throw new IllegalArgumentException("bestie.execution.https." + key + " must be an integer");
    }

    private static void positiveReportAuthLimit(final Map<String, Object> http, final String key) {
        if (!http.containsKey(key)) {
            return;
        }
        if (http.get(key) instanceof Number number) {
            try {
                if (new BigDecimal(number.toString()).intValueExact() > 0) {
                    return;
                }
            } catch (final ArithmeticException ignored) {
                // Fractional or outside the range of an int.
            }
        }
        throw new IllegalArgumentException("Bestie reports.http." + key + " must be a positive integer");
    }

    private static void booleanField(final Map<String, Object> parent, final String key) {
        if (parent.containsKey(key) && !(parent.get(key) instanceof Boolean)) {
            throw new IllegalArgumentException("Bestie " + key + " must be a boolean");
        }
    }

    private void shape(final Map<String, Object> parent, final String key, final Set<String> allowed) {
        if (parent.containsKey(key)) {
            unknown(object(parent.get(key)), allowed);
        }
    }

    private static void definitions(final Object value) {
        object(value).forEach((id, definition) -> {
            checkId(id, ID);
            if (object(definition).containsKey("id")) {
                throw new IllegalArgumentException("Definition ID belongs in the map key");
            }
        });
    }

    private static LinkedHashMap<String, Object> providers(final Object value) {
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("provider.providers must be a list");
        }
        final var result = new LinkedHashMap<String, Object>();
        for (final var item : list) {
            final var provider = object(item);
            if (!(provider.get("id") instanceof String id)) {
                throw new IllegalArgumentException("Provider needs an explicit stable ID");
            }
            checkId(id, PROVIDER_ID);
            if (result.putIfAbsent(id, provider) != null) {
                throw new IllegalArgumentException("Duplicate provider ID: " + id);
            }
        }
        return result;
    }

    private static Map<String, Object> skillJars(final Map<String, Object> bestie) {
        return object(object(bestie.getOrDefault("knowledge", Map.of())).getOrDefault("skillJars", Map.of()));
    }

    private static List<String> ids(final Object value) {
        return ids(value, ID);
    }

    private static List<String> ids(final Object value, final Pattern pattern) {
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("Removal IDs must be a list");
        }
        final var result = new ArrayList<String>();
        for (final var item : list) {
            if (!(item instanceof String id)) {
                throw new IllegalArgumentException("Removal ID must be a string");
            }
            checkId(id, pattern);
            if (result.contains(id)) {
                throw new IllegalArgumentException("Duplicate removal ID");
            }
            result.add(id);
        }
        return result;
    }

    private static void checkId(final String id, final Pattern pattern) {
        if (!pattern.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid stable ID");
        }
    }

    private static void unknown(final Map<String, Object> value, final Set<String> allowed) {
        if (!allowed.containsAll(value.keySet())) {
            throw new IllegalArgumentException("Unknown Bestie configuration property");
        }
    }

    private static void validateKeys(final Object value, final String prefix) {
        if (value instanceof Map<?, ?> map) {
            for (final var entry : map.entrySet()) {
                final var key = entry.getKey().toString();
                if (SCHEMA_HINT.equals(key) && (prefix.equals("bestie") || prefix.startsWith("bestie."))) {
                    throw new IllegalArgumentException("$schema is only supported at the configuration root");
                }
                if (key.contains(".") || key.contains("-") || key.startsWith("yca")) {
                    // Stable IDs and opaque header/option maps are not property names.
                    if (prefix.isEmpty() || OBJECTS.contains(prefix) || prefix.equals("bestie")) {
                        throw new IllegalArgumentException("Use canonical nested configuration properties");
                    }
                }
                validateKeys(entry.getValue(), prefix.isEmpty() ? key : prefix + '.' + key);
            }
        } else if (value instanceof List<?> list) {
            list.forEach(item -> validateKeys(item, prefix + ".*"));
        }
    }

    private static void removeDefinitions(
            final Map<String, Object> target, final String[] path, final int offset, final List<String> ids) {
        final var child = new LinkedHashMap<>(object(target.getOrDefault(path[offset], Map.of())));
        if (offset == path.length - 1) {
            for (final var id : ids) {
                if (child.remove(id) == null) {
                    throw new IllegalArgumentException("Unknown removed definition ID: " + id);
                }
            }
        } else {
            removeDefinitions(child, path, offset + 1, ids);
        }
        target.put(path[offset], child);
    }
}
