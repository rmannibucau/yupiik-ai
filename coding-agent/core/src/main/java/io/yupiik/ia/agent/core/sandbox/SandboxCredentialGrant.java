/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.Set;
import java.util.regex.Pattern;

/** Reference-only authority. The fingerprint binds owner metadata, never a hash of a secret. */
@JsonModel
public record SandboxCredentialGrant(String reference, String revision, String fingerprint, String environment) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern NAME = Pattern.compile("[A-Z_][A-Z0-9_]{0,127}");
    private static final Pattern CREDENTIAL_NAME =
            Pattern.compile("(?:[A-Z][A-Z0-9_]*_)?(?:TOKEN|PASSWORD|SECRET|API_KEY|ACCESS_KEY)");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> RESERVED = Set.of(
            "PATH",
            "HOME",
            "USER",
            "LOGNAME",
            "SHELL",
            "PWD",
            "OLDPWD",
            "TMPDIR",
            "TMP",
            "TEMP",
            "JAVA_HOME",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "JDK_JAVA_OPTIONS",
            "BASH_ENV",
            "ENV",
            "NODE_OPTIONS",
            "PYTHONPATH",
            "PYTHONHOME",
            "PERL5OPT",
            "RUBYOPT",
            "GIT_CONFIG",
            "GIT_CONFIG_GLOBAL",
            "GIT_CONFIG_SYSTEM",
            "HTTP_PROXY",
            "HTTPS_PROXY",
            "ALL_PROXY",
            "NO_PROXY");

    public SandboxCredentialGrant {
        if (reference == null
                || !ID.matcher(reference).matches()
                || revision == null
                || !ID.matcher(revision).matches()
                || fingerprint == null
                || !DIGEST.matcher(fingerprint).matches()
                || environment == null
                || !NAME.matcher(environment).matches()
                || !CREDENTIAL_NAME.matcher(environment).matches()
                || RESERVED.contains(environment)
                || environment.startsWith("LD_")
                || environment.startsWith("DYLD_")
                || environment.startsWith("GIT_CONFIG_")) {
            throw new IllegalArgumentException("Invalid or launcher-owned credential binding");
        }
    }
}
