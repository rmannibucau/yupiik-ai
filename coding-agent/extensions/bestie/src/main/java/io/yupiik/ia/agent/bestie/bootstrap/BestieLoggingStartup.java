/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import io.yupiik.fusion.framework.api.lifecycle.Start;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.logging.jul.YupiikLogManager;

/** Select JUL's manager before startup observers or their dependencies obtain a logger. */
@DefaultScoped
public class BestieLoggingStartup {
    public void start(@OnEvent @Order(Integer.MIN_VALUE) final Start event) {
        final var key = "java.util.logging.manager";
        if (System.getProperty(key) == null) {
            System.setProperty(key, YupiikLogManager.class.getName());
        }
    }
}
