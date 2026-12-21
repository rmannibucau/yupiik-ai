/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import java.util.function.BiPredicate;
import java.util.function.Function;

/** Listener-local permission and verified session identity lookups for browser endpoints. */
public record BestieSessionAuthority(BiPredicate<String, String> permits, Function<String, String> sessionId)
        implements BiPredicate<String, String> {
    @Override
    public boolean test(final String authorization, final String operation) {
        return permits.test(authorization, operation);
    }
}
