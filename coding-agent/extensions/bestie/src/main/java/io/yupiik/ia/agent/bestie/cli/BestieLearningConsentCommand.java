/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords.require;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.io.Stdout;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Direct private-home owner input only. Never a model tool or configuration-import side effect. */
@DefaultScoped
@Command(
        name = {"bestie", "learning", "consent"},
        description =
                "Review, explicitly grant, or revoke expiring learning spend authority. Never imports sources or calls"
                        + " a model.")
public class BestieLearningConsentCommand implements Runnable {
    private final Stdout stdout;
    private final Conf options;
    private final BestieManagement.Owner owner;
    private final BestieLearningSettings settings;
    private final BestieLearningAuthority authority;
    private final KnowledgeRecords records;
    private final JsonMapper mapper;

    public BestieLearningConsentCommand(
            final Conf options,
            final BestieManagement.Owner owner,
            final BestieLearningSettings settings,
            final BestieLearningAuthority authority,
            final KnowledgeRecords records,
            final JsonMapper mapper,
            final Stdout stdout) {
        this.stdout = stdout;
        this.options = options;
        this.owner = Objects.requireNonNull(owner, "Private-home owner required");
        this.settings = settings;
        this.authority = authority;
        this.records = records;
        this.mapper = mapper;
    }

    @Override
    public void run() {
        final var action = options.action() == null ? Operation.review : options.action();
        if (action == Operation.review) {
            final var revision = records.revision();
            final var review = settings.review();
            stdout.stream()
                    .println(mapper.toString(Map.of(
                            "journalRevision",
                            revision,
                            "review",
                            review,
                            "reviewId",
                            KnowledgeCatalog.claimDigest(mapper.toString(review)))));
            return;
        }
        require(options.confirm(), "Explicit --confirm required");
        require(
                options.expectedRevision() != null
                        && options.requestId() != null
                        && !options.requestId().isBlank(),
                "--expected-revision and --request-id required");
        final var humanAction = "private-owner-cli:" + owner.id() + ":" + action + ":" + options.requestId();
        if (action == Operation.revoke) {
            authority.revoke(options.requestId(), options.expectedRevision(), humanAction);
        } else {
            final var review = settings.review();
            require(
                    options.reviewId() != null
                            && options.reviewId().equals(KnowledgeCatalog.claimDigest(mapper.toString(review))),
                    "Review changed; run learning consent --action review again");
            require(review.authorization() != null, review.reason());
            require(options.expiresAt() != null, "Explicit --expires-at required");
            authority.authorize(
                    options.requestId(),
                    options.expectedRevision(),
                    humanAction,
                    review.authorization(),
                    Instant.parse(options.expiresAt()));
        }
        stdout.stream().println(mapper.toString(Map.of("action", action, "journalRevision", records.revision())));
    }

    @io.yupiik.fusion.framework.build.api.json.JsonModel
    public enum Operation {
        review,
        grant,
        revoke
    }

    @RootConfiguration("bestie.learning.consent")
    public record Conf(
            @Property(documentation = "review (default), grant, or revoke.")
            Operation action,

            @Property(value = "review-id", documentation = "Exact reviewId printed by the reviewed command.")
            String reviewId,

            @Property(value = "expected-revision", documentation = "Journal revision printed by review.")
            Long expectedRevision,

            @Property(value = "request-id", documentation = "Stable unique owner mutation identifier.")
            String requestId,

            @Property(value = "expires-at", documentation = "Explicit ISO-8601 grant expiry instant.")
            String expiresAt,

            @Property(defaultValue = "false", documentation = "Explicitly approve the grant or revocation.")
            boolean confirm) {}
}
