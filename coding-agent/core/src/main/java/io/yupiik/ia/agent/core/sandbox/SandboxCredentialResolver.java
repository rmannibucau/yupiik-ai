/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.sandbox;

/** Trusted launch-time adapter; revalidate the reference before looking up its value. */
@FunctionalInterface
public interface SandboxCredentialResolver {
    SandboxCredentialResolver DENY = grant -> {
        throw new SecurityException("Credential launch authority unavailable");
    };

    String resolve(SandboxCredentialGrant grant);
}
