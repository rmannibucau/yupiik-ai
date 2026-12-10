/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Explicit test launch inputs, not inherited Surefire properties or developer secret locations. */
public final class BestieAdmissionTestDefaults {
    private BestieAdmissionTestDefaults() {}

    public static Map<String, String> configuration(final Path home, final Map<String, String> overrides) {
        final var values = new LinkedHashMap<String, String>();
        // Deliberately absent files under the test's private temporary directory. Never create/read secrets.
        values.put(
                "yca.secrets.maven.settings",
                home.resolve("unused-maven/settings.xml").toString());
        values.put(
                "yca.secrets.maven.masterSecret",
                home.resolve("unused-maven/settings-security4.xml").toString());
        values.putAll(overrides);
        return Map.copyOf(values);
    }

    public static List<String> arguments(final Path home, final Map<String, String> overrides) {
        final var values = configuration(home, overrides);
        return List.of(
                "--secrets-maven-settings", values.get("yca.secrets.maven.settings"),
                "--secrets-maven-masterSecret", values.get("yca.secrets.maven.masterSecret"));
    }
}
