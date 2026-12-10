/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.framework.build.api.json.JsonModel;

/** Controls registration of implicit browser login, independently from explicit login commands. */
@JsonModel
@RootConfiguration("yca.interactiveLogin")
public record InteractiveLoginConfiguration(
        @Property(
                defaultValue = "true",
                documentation =
                        "Register automatic interactive provider login at startup. On by default. Headless distributions turn this off "
                                + "without disabling other startup actions.")
        boolean enabled) {}
