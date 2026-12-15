/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Compiles task ceilings conservatively. Unsupported allow-glob intersections fail admission. */
public final class SandboxPolicyResolver {
    public SandboxConfiguration resolve(final SandboxConfiguration root, final TaskSandboxPolicy task) {
        final var layers = new ArrayList<SandboxPaths>();
        if (task.privateTaskHome() != null) {
            final var rootFs = root.filesystem();
            // In owner-composed policies, workdir denotes the command workspace, not controller metadata.
            layers.add(new SandboxPaths(
                    withWorkspace(rootFs.allowRead(), task.workspace()),
                    withWorkspace(rootFs.allowWrite(), task.workspace()),
                    rootFs.denyRead(),
                    rootFs.denyWrite(),
                    task.workspace(),
                    task.workspace(),
                    task.scratch()));
        } else {
            layers.add(paths(root.filesystem(), task));
            layers.add(paths(
                    new SandboxFilesystemConfiguration(
                            List.of(
                                    task.workspace().toString(),
                                    task.taskDirectory().toString()),
                            List.of(
                                    task.workspace().toString(),
                                    task.taskDirectory().toString()),
                            List.of(),
                            List.of()),
                    task));
        }
        task.filesystem()
                .forEach(fs -> layers.add(paths(
                        new SandboxFilesystemConfiguration(
                                fs.allowRead() == null ? List.of("/") : fs.allowRead(),
                                fs.allowWrite() == null ? List.of("/") : fs.allowWrite(),
                                fs.denyRead(),
                                fs.denyWrite()),
                        task)));
        final var read = intersect(layers, "read");
        final var write = task.mode() == AgentMode.PLAN ? new ArrayList<String>() : intersect(layers, "write");
        if (task.privateTaskHome() != null) {
            for (final var roots : List.of(read, write)) {
                for (final var rule : roots) {
                    final var path = Path.of(rule);
                    checkPrivateRoots(task, path);
                    checkPrivateRoots(task, SandboxPaths.canonical(path));
                }
            }
        }
        // Scratch is a trusted, freshly provisioned scope capability, not an inherited task grant.
        read.add(task.scratch().toString());
        write.add(task.scratch().toString());
        final var denyRead = new ArrayList<String>();
        final var denyWrite = new ArrayList<String>();
        layers.forEach(layer -> {
            denyRead.addAll(layer.rules().get("denyRead"));
            denyWrite.addAll(layer.rules().get("denyWrite"));
        });
        if (!task.repositoryControl()) {
            denyWrite.add(task.workspace().resolve(".git").toString());
        }
        final var fs = new SandboxFilesystemConfiguration(
                List.copyOf(read), List.copyOf(write), List.copyOf(denyRead), List.copyOf(denyWrite));
        final var effective = paths(fs, task);
        if (!effective.allowed(task.scratch(), true)) {
            throw new TaskSandboxDeniedException(
                    task.scopeId(), "scratch-hard-deny", task.scratch().toString());
        }
        if (task.repositoryControl() && !effective.allowed(task.workspace().resolve(".git"), true)) {
            throw new TaskSandboxDeniedException(
                    task.scopeId(),
                    "repository-control-conflict",
                    task.workspace().toString());
        }
        // Network task lists replace ecosystem defaults, but cannot exceed the trusted root list.
        requireNetworkSubset(task.allowedDomains(), root.network().allowedDomains());
        return new SandboxConfiguration(
                true,
                root.helper(),
                fs,
                new SandboxNetworkConfiguration(task.allowedDomains()),
                List.of(),
                root.macOs(),
                // Reference grants remain on TaskSandboxPolicy and are resolved by SessionSandbox only
                // at Linux command launch. Never materialize values into a compiled/persistable config.
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
    }

    private List<String> withWorkspace(final List<String> rules, final Path workspace) {
        final var result = new ArrayList<String>();
        result.add(workspace.toString());
        if (rules != null) {
            result.addAll(rules);
        }
        return result;
    }

    private void checkPrivateRoots(final TaskSandboxPolicy task, final Path path) {
        if ((overlaps(path, task.privateTaskHome())
                        && !path.startsWith(task.workspace())
                        && !path.startsWith(task.scratch()))
                || (overlaps(path, task.scratch().getParent()) && !path.startsWith(task.scratch()))) {
            throw new IllegalArgumentException("Task filesystem grant overlaps private controller or scratch data");
        }
    }

    private boolean overlaps(final Path left, final Path right) {
        return left.startsWith(right) || right.startsWith(left);
    }

    public void requireNetworkSubset(final List<String> requested, final List<String> ceiling) {
        for (final var raw : requested) {
            final var rule = SandboxDestinations.normalizeRule(raw);
            if (ceiling.stream()
                    .map(SandboxDestinations::normalizeRule)
                    .noneMatch(parent -> containsDomain(parent, rule))) {
                throw new IllegalArgumentException("Task network rule exceeds immediate ceiling: " + rule);
            }
        }
    }

    private boolean containsDomain(final String parent, final String child) {
        if (parent.equals(child)) {
            return true;
        }
        // Compare host labels AND ports, using the already validated parser's normalized representation.
        if (!parent.startsWith("*.")) {
            return false;
        }
        final var suffix = parent.substring(1);
        return child.endsWith(suffix) && child.length() > suffix.length();
    }

    private SandboxPaths paths(final SandboxFilesystemConfiguration fs, final TaskSandboxPolicy task) {
        return new SandboxPaths(
                fs.allowRead(),
                fs.allowWrite(),
                fs.denyRead(),
                fs.denyWrite(),
                task.taskDirectory(),
                task.workspace(),
                task.scratch());
    }

    private ArrayList<String> intersect(final List<SandboxPaths> layers, final String kind) {
        List<Path> current = null;
        for (final var layer : layers) {
            final var rules = layer.rules().get(kind);
            if (rules.stream().anyMatch(rule -> rule.startsWith("glob:"))) {
                throw new IllegalArgumentException(
                        "unsupported-capability: task allow-glob intersection; use literal roots");
            }
            final var next = rules.stream().map(Path::of).toList();
            if (current == null) {
                current = next;
            } else {
                final var intersection = new ArrayList<Path>();
                for (final var left : current) {
                    for (final var right : next) {
                        if (left.startsWith(right)) {
                            intersection.add(left);
                        } else if (right.startsWith(left)) {
                            intersection.add(right);
                        }
                    }
                }
                current = intersection;
            }
        }
        return new ArrayList<>(
                current == null
                        ? List.of()
                        : current.stream().distinct().map(Path::toString).toList());
    }
}
