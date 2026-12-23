/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.coordinator;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.schedule.AutomationDefinition;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskProjectMembership;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/** Revalidates the real configuration on each admission/tick; never caches stale executable definitions. */
@ApplicationScoped
public class ConfigurationCatalog implements Supplier<CoordinatorModels.Catalog> {
    private final BestieConfigurationService configuration;
    private final JsonMapper mapper;

    public ConfigurationCatalog(final BestieConfigurationService configuration, final JsonMapper mapper) {
        this.configuration = configuration;
        this.mapper = mapper;
    }

    @Override
    public CoordinatorModels.Catalog get() {
        final var resolved = configuration.resolve();
        final var bestie = object(resolved.effective().getOrDefault("bestie", Map.of()));
        final var tasks = new LinkedHashMap<String, CoordinatorModels.Task>();
        object(bestie.getOrDefault("tasks", Map.of())).forEach((id, value) -> {
            final var json = mapper.toString(canonical(value));
            tasks.put(id, new CoordinatorModels.Task(digest(json), mapper.fromString(TaskDefinition.class, json)));
        });
        final var automations = new LinkedHashMap<String, CoordinatorModels.Automation>();
        object(bestie.getOrDefault("automations", Map.of())).forEach((id, value) -> {
            final var json = mapper.toString(canonical(value));
            // First observation of each enabled revision is durably anchored by BestieCoordinator.
            automations.put(
                    id,
                    new CoordinatorModels.Automation(
                            digest(json), null, mapper.fromString(AutomationDefinition.class, json)));
        });
        final var projects = new LinkedHashMap<String, Supplier<Path>>();
        resolved.settings().projects().forEach((id, project) -> {
            if (project.path() != null) {
                projects.put(id, project::directory);
            }
        });
        return new CoordinatorModels.Catalog(
                resolved.snapshot().revision(),
                tasks,
                automations,
                new TaskProjectMembership(projects, projectAssignments(tasks, automations)));
    }

    public static Map<String, String> projectAssignments(
            final Map<String, CoordinatorModels.Task> tasks,
            final Map<String, CoordinatorModels.Automation> automations) {
        final var assignments = new LinkedHashMap<String, String>();
        tasks.forEach((id, task) -> {
            if (task.definition().project() != null) {
                assignments.put(id, task.definition().project());
            }
        });
        automations.forEach((id, automation) -> {
            final var action = automation.definition().action();
            if (action != null
                    && "agent-task".equals(action.type())
                    && action.task() == null
                    && action.project() != null) {
                assignments.put("automation:" + id, action.project());
            }
        });
        return assignments;
    }

    private Object canonical(final Object value) {
        if (value instanceof Map<?, ?>) {
            final var result = new TreeMap<String, Object>();
            object(value).forEach((key, item) -> result.put(key, canonical(item)));
            return result;
        }
        if (value instanceof List<?> items) {
            return items.stream().map(this::canonical).toList();
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object value) {
        if (!(value instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String))) {
            throw new IllegalArgumentException("Expected a configuration object");
        }
        return (Map<String, Object>) value;
    }

    private String digest(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
