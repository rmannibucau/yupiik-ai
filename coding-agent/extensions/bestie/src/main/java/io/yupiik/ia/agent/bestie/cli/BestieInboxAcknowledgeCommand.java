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
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.service.PrivateArtifacts;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.Map;

/** Explicit local-owner action on a presented revision, never an execution or attention resolution. */
@DefaultScoped
@Command(
        name = {"bestie", "inbox", "acknowledge"},
        description =
                "Acknowledge one explicitly presented inbox revision without resolving attention or changing outcome.")
public class BestieInboxAcknowledgeCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final InboxService inbox;
    private final JsonMapper mapper;

    public BestieInboxAcknowledgeCommand(
            final Conf options, final InboxService inbox, final JsonMapper mapper, final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.inbox = inbox;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        if (options.ownerId() == null
                || options.ownerId().isBlank()
                || options.id() == null
                || options.id().isBlank()
                || options.transactionId() == null
                || options.transactionId().isBlank()
                || options.revision() < 1
                || options.expectedJournalRevision() < 0) {
            throw new IllegalArgumentException(
                    "inbox acknowledge requires --owner-id, --id, positive --revision, nonnegative"
                            + " --expected-journal-revision and --transaction-id");
        }
        PrivateArtifacts.identifier(options.ownerId());
        PrivateArtifacts.identifier(options.id());
        PrivateArtifacts.identifier(options.transactionId());
        final var receipt = inbox.acknowledge(
                options.transactionId(),
                options.expectedJournalRevision(),
                options.ownerId(),
                options.id(),
                options.revision());
        stdout.stream()
                .println(mapper.toString(Map.of(
                        "id", options.id(),
                        "ownerId", options.ownerId(),
                        "acknowledgedRevision", options.revision(),
                        "journalRevision", receipt.sequence(),
                        "transactionId", receipt.transactionId())));
    }

    @RootConfiguration("bestie.inbox.acknowledge")
    public record Conf(
            @Property(
                    value = "owner-id",
                    documentation = "Explicit local owner's read-marker identity, not a credential.")
            String ownerId,

            @Property(value = "id", documentation = "Explicit inbox identity from listing.")
            String id,

            @Property(
                    value = "revision",
                    defaultValue = "-1",
                    documentation = "Content revision actually presented; never implicitly the latest revision.")
            long revision,

            @Property(
                    value = "expected-journal-revision",
                    defaultValue = "-1",
                    documentation = "Journal CAS revision from listing; stale writes fail without automatic retry.")
            long expectedJournalRevision,

            @Property(
                    value = "transaction-id",
                    documentation =
                            "Required stable idempotency identity; reuse only for exactly the same acknowledgment.")
            String transactionId) {}
}
