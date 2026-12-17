/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.secrets;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;

@RootConfiguration("yca.bestie.vault")
public record BestieVaultConfiguration(
        @Property(documentation = "Path to the systemd credential used to unlock the vault.")
        String credentialFile,

        @Property(
                defaultValue = BestieVaultConfiguration.DEFAULT_ITERATIONS,
                documentation =
                        "PBKDF2 iterations for report passwords. All processes sharing a vault must use the same value. Lower values weaken password protection and are intended only for synthetic tests.")
        int reportPbkdf2Iterations) {
    public static final String ITERATIONS_PROPERTY = "yca.bestie.vault.reportPbkdf2Iterations";
    private static final String DEFAULT_ITERATIONS = "600000";

    public BestieVaultConfiguration {
        validateIterations(reportPbkdf2Iterations);
    }

    public static int validateIterations(final int iterations) {
        if (iterations <= 0) {
            throw new IllegalArgumentException("Invalid report PBKDF2 iteration count");
        }
        return iterations;
    }

    /** Standalone callers provide their own unlock backend instead of using Fusion. */
    public static BestieVaultConfiguration standalone() {
        return new BestieVaultConfiguration(
                null, Integer.parseInt(System.getProperty(ITERATIONS_PROPERTY, DEFAULT_ITERATIONS)));
    }
}
