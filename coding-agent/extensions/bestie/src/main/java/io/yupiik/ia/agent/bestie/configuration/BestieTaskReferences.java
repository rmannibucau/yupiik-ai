/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Local, value-free reference diagnostics over the effective (already merged) declarations. */
final class BestieTaskReferences {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    private BestieTaskReferences() {}

    static boolean validId(final String id) {
        return ID.matcher(id).matches();
    }

    static List<String> issues(
            final Map<String, Object> tasks,
            final Map<String, Object> automations,
            final Map<String, Object> projects,
            final Map<String, Object> policies,
            final boolean complete) {
        final var issues = new ArrayList<String>();
        tasks.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (validId(entry.getKey()) && entry.getValue() instanceof Map<?, ?> task) {
                checkTask(issues, "Task " + entry.getKey(), task, projects, policies, complete);
            }
        });
        automations.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            if (validId(entry.getKey())
                    && entry.getValue() instanceof Map<?, ?> automation
                    && automation.get("action") instanceof Map<?, ?> action
                    && "agent-task".equals(action.get("type"))) {
                final var label = "Automation " + entry.getKey();
                if (action.containsKey("task")) {
                    if (!bound(action.get("task"), tasks)) {
                        issues.add(label + " must reference a configured task.");
                    }
                } else {
                    checkTask(issues, label, action, projects, policies, complete);
                }
            }
        });
        return List.copyOf(issues);
    }

    private static void checkTask(
            final List<String> issues,
            final String label,
            final Map<?, ?> task,
            final Map<String, Object> projects,
            final Map<String, Object> policies,
            final boolean complete) {
        if ((complete || task.containsKey("project")) && !bound(task.get("project"), projects)) {
            issues.add(label + " must reference a configured project.");
        }
        if ((complete || task.containsKey("executionPolicy")) && !bound(task.get("executionPolicy"), policies)) {
            issues.add(label + " must reference a configured execution policy.");
        }
    }

    private static boolean bound(final Object id, final Map<String, Object> definitions) {
        return id instanceof String name && validId(name) && definitions.get(name) instanceof Map<?, ?>;
    }
}
