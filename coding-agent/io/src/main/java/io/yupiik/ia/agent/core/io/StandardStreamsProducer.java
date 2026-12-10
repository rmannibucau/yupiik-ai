/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.io;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.order.Order;
import io.yupiik.fusion.framework.build.api.scanning.Bean;

/** The process boundary; application code consumes the injectable borrowed streams. */
@DefaultScoped
public class StandardStreamsProducer {
    @Bean
    @ApplicationScoped
    @Order(0)
    public Stdout stdout() {
        return new Stdout(System.out);
    }

    @Bean
    @ApplicationScoped
    @Order(0)
    public Stderr stderr() {
        return new Stderr(System.err);
    }
}
