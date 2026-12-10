/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import java.util.Map;
import org.junit.jupiter.api.Test;

@FusionSupport(modules = CustomToolEnvironmentSecretsTest.Module.class)
class CustomToolEnvironmentSecretsTest {
    @Test
    void literalTokensUseExistingSecretNamePolicy(@Fusion final CodingAgentConfiguration configuration) {
        final var values =
                new EnvironmentSecretValuesContributor(configuration, new SecretNames(configuration)).values();
        assertTrue(values.contains("private-custom-mail-token"));
        assertFalse(values.contains("public-account-name"));
    }

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of(
                    "yca.tools.custom.length", "1",
                    "yca.tools.custom.0.enabled", "false",
                    "yca.tools.custom.0.environment.set",
                            "MAIL_TOKEN=private-custom-mail-token\nMAIL_ACCOUNT=public-account-name"));
        }
    }
}
