/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Literal reference grammar only. Parsing/completion never unlocks a vault or resolves a value. */
public final class TaskSecretReferences {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final String PREFIX = "${secrets.";
    private static final Pattern PARTIAL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

    private TaskSecretReferences() {}

    public static String name(final String expression) {
        if (expression == null || !expression.startsWith(PREFIX) || !expression.endsWith("}")) {
            throw new IllegalArgumentException("An entire secret reference is required");
        }
        final var name = expression.substring(PREFIX.length(), expression.length() - 1);
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid secret reference");
        }
        return name;
    }

    public static boolean isReference(final String expression) {
        if (expression == null || !expression.startsWith(PREFIX)) {
            return false;
        }
        name(expression);
        return true;
    }

    /** Select only explicit name/destination grants. Never interpret a literal as a secret or use ambient env. */
    public static Map<String, String> select(
            final Map<String, String> environment, final Map<String, Set<String>> permittedDestinations) {
        Objects.requireNonNull(environment);
        Objects.requireNonNull(permittedDestinations);
        if (environment.size() > 32) {
            throw new IllegalArgumentException("Too many task secret bindings");
        }
        return environment.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(
                        entry -> {
                            // Retain the existing command-environment restrictions, including launcher/interpreter
                            // variables.
                            new SandboxCredentialGrant("reference", "revision", "0".repeat(64), entry.getKey());
                            return entry.getKey();
                        },
                        entry -> {
                            final var selected = name(entry.getValue());
                            if (!permittedDestinations
                                    .getOrDefault(selected, Set.of())
                                    .contains(entry.getKey())) {
                                throw new SecurityException("Task secret binding is not authorized");
                            }
                            return selected;
                        }));
    }

    /** Explicit policy/model/destination metadata only; never enumerate a vault or acquire an unlock. */
    public static Set<String> authorizedNames(
            final Map<String, BestieWorkerCredentials.Reference> references,
            final Set<String> credentialCeiling,
            final String modelRef,
            final String environment) {
        Objects.requireNonNull(references);
        Objects.requireNonNull(credentialCeiling);
        new SandboxCredentialGrant("reference", "revision", "0".repeat(64), environment);
        final var names = new HashMap<String, Integer>();
        final var approved = new HashSet<String>();
        for (final var id : credentialCeiling) {
            final var reference = references.get(id);
            if (reference != null
                    && environment.equals(reference.environment())
                    && isReference(reference.configurationKey())) {
                final var name = name(reference.configurationKey());
                names.merge(name, 1, Integer::sum);
                if (reference.enabled()
                        && reference.allowOutputDisclosure()
                        && "local-trust".equals(reference.trustMode())
                        && modelRef != null
                        && reference.allowedModelRefs().contains(modelRef)) {
                    approved.add(name);
                }
            }
        }
        return names.entrySet().stream()
                .filter(entry -> entry.getValue() == 1 && approved.contains(entry.getKey()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Names only, already filtered by owner/task authority; no masked previews or values enter completion. */
    public static List<String> complete(final String input, final Set<String> authorizedNames) {
        Objects.requireNonNull(authorizedNames);
        if (input == null || !input.startsWith(PREFIX) || input.length() > PREFIX.length() + 128) {
            return List.of();
        }
        final var prefix = input.substring(PREFIX.length());
        if (!prefix.isEmpty() && !PARTIAL_NAME.matcher(prefix).matches()) {
            return List.of();
        }
        return authorizedNames.stream()
                .filter(candidate -> NAME.matcher(candidate).matches() && candidate.startsWith(prefix))
                .sorted()
                .limit(256)
                .map(candidate -> PREFIX + candidate + "}")
                .toList();
    }
}
