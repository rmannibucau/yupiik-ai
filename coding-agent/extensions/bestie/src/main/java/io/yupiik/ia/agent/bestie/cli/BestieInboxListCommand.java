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
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.io.Stdout;
import java.util.Map;

/** Local private-home owner adapter; an owner marker identity is not an authorization credential. */
@DefaultScoped
@Command(
        name = {"bestie", "inbox", "list"},
        description = "List existing bounded inbox metadata as JSON without acknowledgment, model calls or activation.")
public class BestieInboxListCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final InboxService inbox;
    private final BestieJournal journal;
    private final JsonMapper mapper;

    public BestieInboxListCommand(
            final Conf options,
            final InboxService inbox,
            final BestieJournal journal,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.inbox = inbox;
        this.journal = journal;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        if (options.ownerId() == null || options.ownerId().isBlank()) {
            throw new IllegalArgumentException("inbox list requires --owner-id");
        }
        PrivateArtifacts.identifier(options.ownerId());
        // Sample before listing: concurrent changes must cause a stale CAS, not silently authorize a newer write.
        final var revision = journal.snapshot().revision();
        final var items = inbox.list(options.ownerId(), options.unreadOnly(), options.attentionOnly());
        // Content is bounded and secret-checked by InboxService; JSON keeps metadata inert, not terminal markup.
        stdout.stream().println(mapper.toString(Map.of("journalRevision", revision, "items", items)));
    }

    @RootConfiguration("bestie.inbox.list")
    public record Conf(
            @Property(
                    value = "owner-id",
                    documentation = "Explicit local owner's read-marker identity, not a credential.")
            String ownerId,

            @Property(
                    value = "unread-only",
                    defaultValue = "false",
                    documentation = "Return only unread content revisions.")
            boolean unreadOnly,

            @Property(
                    value = "attention-only",
                    defaultValue = "false",
                    documentation = "Return only items needing attention, independently of read state.")
            boolean attentionOnly) {}
}
