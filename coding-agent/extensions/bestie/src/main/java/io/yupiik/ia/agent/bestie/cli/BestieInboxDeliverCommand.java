/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.core.io.Stdout;

/** Explicit local-owner delivery reconciliation; never retries the execution that produced the result. */
@DefaultScoped
@Command(
        name = {"bestie", "inbox", "deliver"},
        description = "Deliver a committed run observation to the inbox without executing or acknowledging work.")
public class BestieInboxDeliverCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieRunDelivery delivery;
    private final JsonMapper mapper;

    public BestieInboxDeliverCommand(
            final Conf options, final BestieRunDelivery delivery, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.delivery = delivery;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        if (options.runId() == null || options.runId().isBlank()) {
            throw new IllegalArgumentException("inbox deliver requires --run-id");
        }
        stdout.stream().println(mapper.toString(delivery.deliver(options.runId())));
    }

    @RootConfiguration("bestie.inbox.deliver")
    public record Conf(
            @Property(value = "run-id", documentation = "Existing committed logical run identity.")
            String runId) {}
}
