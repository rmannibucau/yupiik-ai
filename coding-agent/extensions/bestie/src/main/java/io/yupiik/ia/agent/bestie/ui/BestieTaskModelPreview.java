/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.core.wiring.ProviderManager;

/** Defers provider injection until the task editor requests model hints. */
@ApplicationScoped
public class BestieTaskModelPreview {
    private final ProviderManager providers;

    protected BestieTaskModelPreview() {
        this(null);
    }

    public BestieTaskModelPreview(final ProviderManager providers) {
        this.providers = providers;
    }

    public ProviderManager providers() {
        return providers;
    }
}
