/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Immutable permission to request on-demand owner input, not permission to use a secret.
 * No terminal detection, configuration-file override, credential access or startup unlocking.
 * Trusted embedders can replace the injected instance; clients cannot mutate a running invocation.
 */
public record BestieInvocationPolicy(boolean interactive) {
    /** Explicit argv suffix for every unattended descendant, independent of its parent's policy. */
    public static List<String> unattendedArguments() {
        return List.of("--interactive", "false");
    }

    /**
     * Resolve invocation argv only. The option is optional, its value is not: exactly true or false.
     * Duplicate options are rejected, including equal duplicates. Payload after -- is never parsed.
     * Worker identity is derived from positional command words, never from option values.
     */
    public static BestieInvocationPolicy resolve(final List<String> arguments) {
        final var values = List.copyOf(Objects.requireNonNull(arguments, "arguments"));
        final var command = new ArrayList<String>();
        Boolean requested = null;
        for (int index = 0; index < values.size(); index++) {
            final var token = values.get(index);
            if ("--".equals(token)) {
                break;
            }
            if ("--interactive".equals(token) || token.startsWith("--interactive=")) {
                if (requested != null) {
                    throw new IllegalArgumentException("--interactive must be specified at most once");
                }
                final String value;
                if (token.startsWith("--interactive=")) {
                    value = token.substring("--interactive=".length());
                } else {
                    if (++index == values.size()) {
                        throw new IllegalArgumentException("--interactive requires true or false");
                    }
                    value = values.get(index);
                }
                requested = parseInteractive(value);
            } else if (token.startsWith("-")) {
                // Match the launcher's value-consuming options without interpreting their values
                // as command identity. Negations and help do not consume a following token.
                if (!token.contains("=")
                        && !token.startsWith("--no-")
                        && !"--help".equals(token)
                        && index + 1 < values.size()
                        && !values.get(index + 1).startsWith("-")) {
                    index++;
                }
            } else {
                command.add(token);
            }
        }
        final var bestie = command.size() >= 2 && "bestie".equals(command.getFirst());
        final var worker = bestie && "worker".equals(command.get(1));
        final var server = bestie && "serve".equals(command.get(1));
        return new BestieInvocationPolicy(!worker && (requested == null ? !server : requested));
    }

    /** Strict validation also used at configuration registration, before any command runs. */
    public static boolean parseInteractive(final String value) {
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("--interactive requires exactly true or false");
        };
    }
}
